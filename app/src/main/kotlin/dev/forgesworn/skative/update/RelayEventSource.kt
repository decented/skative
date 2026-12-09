package dev.forgesworn.skative.update

import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.UUID
import java.util.concurrent.TimeUnit

/** What one round of querying the release relays turned up. */
sealed class FetchResult {
    /**
     * At least one relay answered the REQ (an EVENT or an EOSE, per NIP-01 —
     * see the isAnsweringFrameType comment in tools/release/release-helpers.mjs).
     * [events] may still be empty: "no release exists yet" is a real answer,
     * not a failure.
     */
    data class Answered(val events: List<NostrEvent>) : FetchResult()

    /** No relay answered before its timeout — the caller should read this as Unreachable, not Current. */
    object NoAnswer : FetchResult()
}

/** Queries Nostr relays for release announcements. Swappable so tests never touch the network. */
fun interface ReleaseEventSource {
    suspend fun fetch(relays: List<String>, kind: Int, channel: String, authors: List<String>): FetchResult
}

/**
 * NIP-01 REQ over a raw OkHttp WebSocket per relay, run in parallel, merged
 * into one [FetchResult]. Collects EVENTs until EOSE or [perRelayTimeoutMs]
 * per relay (docs/decisions-v0.2.md §8: "8 s timeout"). Never throws — every
 * failure mode (connect failure, malformed frame, timeout) degrades to that
 * one relay simply not answering.
 */
class OkHttpReleaseEventSource(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // a WebSocket read has no fixed timeout; perRelayTimeoutMs bounds it instead
        .build(),
    private val perRelayTimeoutMs: Long = 8_000L,
) : ReleaseEventSource {

    override suspend fun fetch(relays: List<String>, kind: Int, channel: String, authors: List<String>): FetchResult =
        coroutineScope {
            val perRelay = relays.map { relay -> async { fetchFromRelay(relay, kind, channel, authors) } }
            val results = perRelay.awaitAll()
            val answered = results.filterIsInstance<RelayOutcome.Answered>()
            if (answered.isEmpty()) FetchResult.NoAnswer else FetchResult.Answered(answered.flatMap { it.events })
        }

    private sealed class RelayOutcome {
        data class Answered(val events: List<NostrEvent>) : RelayOutcome()
        object NotAnswered : RelayOutcome()
    }

    private suspend fun fetchFromRelay(
        relay: String,
        kind: Int,
        channel: String,
        authors: List<String>,
    ): RelayOutcome {
        val collected = Collected()
        val outcome = try {
            withTimeoutOrNull(perRelayTimeoutMs) {
                awaitEoseOrClose(relay, kind, channel, authors, collected)
            }
        } catch (_: Exception) {
            null
        }
        val events = collected.snapshot()
        return outcome ?: if (events.isNotEmpty()) {
            RelayOutcome.Answered(events)
        } else {
            RelayOutcome.NotAnswered
        }
    }

    private suspend fun awaitEoseOrClose(
        relay: String,
        kind: Int,
        channel: String,
        authors: List<String>,
        collected: Collected,
    ): RelayOutcome {
        val done = CompletableDeferred<RelayOutcome>()
        val subId = "skative-update-" + UUID.randomUUID().toString().take(8)
        val request = try {
            Request.Builder().url(relay).build()
        } catch (_: Exception) {
            return RelayOutcome.NotAnswered
        }

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(buildReq(subId, kind, channel, authors))
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                // A relay frame is untrusted input: any parsing problem here must degrade to
                // "ignore this frame", never crash the OkHttp dispatcher thread.
                try {
                    handleFrame(text, webSocket)
                } catch (_: Exception) {
                    Unit
                }
            }

            private fun handleFrame(text: String, webSocket: WebSocket) {
                val frame = try {
                    Json.parseToJsonElement(text).jsonArray
                } catch (_: Exception) {
                    return
                }
                val type = frame.getOrNull(0)?.jsonPrimitive?.content ?: return
                when (type) {
                    "EVENT" -> {
                        val eventJson = frame.getOrNull(2) ?: return
                        try {
                            // Only what was asked for counts towards the cap, so
                            // a relay cannot crowd the release out with junk.
                            val event = NostrEvent.fromJson(eventJson.jsonObject)
                            if (event.kind == kind && authors.any { it.equals(event.pubkey, ignoreCase = true) } && event.verify()) {
                                collected.add(event)
                            }
                        } catch (_: Exception) {
                            // one malformed EVENT frame does not spoil the rest
                        }
                    }
                    "EOSE" -> {
                        webSocket.close(1000, null)
                        done.complete(RelayOutcome.Answered(collected.snapshot()))
                    }
                    "CLOSED" -> {
                        // A refusal (auth-required, rate-limited, ...) is not an answer.
                        done.complete(RelayOutcome.NotAnswered)
                    }
                    else -> Unit // NOTICE and anything else: ignored
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                done.complete(RelayOutcome.NotAnswered)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                val events = collected.snapshot()
                done.complete(if (events.isNotEmpty()) RelayOutcome.Answered(events) else RelayOutcome.NotAnswered)
            }
        }

        val webSocket = client.newWebSocket(request, listener)
        try {
            return done.await()
        } finally {
            webSocket.cancel()
        }
    }

    /**
     * One relay's events, written on OkHttp's reader thread and read by the
     * coroutine waiting on it, so guarded; and capped, since the REQ asks
     * for [REQ_LIMIT] and a relay that sends without end is not answering.
     */
    internal class Collected {
        private val events = ArrayList<NostrEvent>()

        fun add(event: NostrEvent) = synchronized(events) {
            if (events.size < MAX_EVENTS_PER_RELAY) events.add(event)
        }

        fun snapshot(): List<NostrEvent> = synchronized(events) { events.toList() }
    }

    private fun buildReq(subId: String, kind: Int, channel: String, authors: List<String>): String {
        val filter = buildJsonObject {
            put("kinds", buildJsonArray { add(JsonPrimitive(kind)) })
            put("authors", buildJsonArray { authors.forEach { add(JsonPrimitive(it)) } })
            put("#d", buildJsonArray { add(JsonPrimitive(channel)) })
            put("limit", JsonPrimitive(REQ_LIMIT))
        }
        return buildJsonArray {
            add(JsonPrimitive("REQ"))
            add(JsonPrimitive(subId))
            add(filter)
        }.toString()
    }

    internal companion object {
        const val REQ_LIMIT = 10

        /** Far more than [REQ_LIMIT]; past this, a relay's further events are dropped. */
        const val MAX_EVENTS_PER_RELAY = 50
    }
}
