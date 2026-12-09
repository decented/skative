package dev.forgesworn.skative.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

private val JSON = Json { ignoreUnknownKeys = true; isLenient = false }

/**
 * A NIP-01 subscription filter.
 *
 * `tags` holds the `#<letter>` filters with the `#` stripped, so
 * `mapOf("d" to listOf("claim-uuid"))` serialises as `"#d": ["claim-uuid"]`.
 * Every field is nullable and an absent field is simply omitted: NIP-01 draws
 * a hard line between "no `kinds` constraint" and `"kinds": []`, which matches
 * nothing, and conflating the two silently returns an empty result set.
 */
data class Filter(
    val ids: List<String>? = null,
    val authors: List<String>? = null,
    val kinds: List<Int>? = null,
    val tags: Map<String, List<String>> = emptyMap(),
    val since: Long? = null,
    val until: Long? = null,
    val limit: Int? = null,
) {
    fun toJson(): JsonObject = buildJsonObject {
        ids?.let { putJsonArray("ids") { it.forEach { v -> add(v) } } }
        authors?.let { putJsonArray("authors") { it.forEach { v -> add(v) } } }
        kinds?.let { putJsonArray("kinds") { it.forEach { v -> add(v) } } }
        // Sorted so the encoded frame is deterministic; relays do not care, but
        // a test asserting on the wire text, and a cache keyed on it, both do.
        for ((name, values) in tags.toSortedMap()) {
            putJsonArray("#$name") { values.forEach { v -> add(v) } }
        }
        since?.let { put("since", it) }
        until?.let { put("until", it) }
        limit?.let { put("limit", it) }
    }

    companion object {
        fun fromJson(json: JsonObject): Filter = Filter(
            ids = json["ids"]?.jsonArray?.map { it.jsonPrimitive.content },
            authors = json["authors"]?.jsonArray?.map { it.jsonPrimitive.content },
            kinds = json["kinds"]?.jsonArray?.map { it.jsonPrimitive.int },
            tags = json.entries
                .filter { it.key.length >= 2 && it.key.startsWith('#') }
                .associate { (key, value) -> key.substring(1) to value.jsonArray.map { it.jsonPrimitive.content } },
            since = json["since"]?.jsonPrimitive?.long,
            until = json["until"]?.jsonPrimitive?.long,
            limit = json["limit"]?.jsonPrimitive?.int,
        )
    }
}

/** A frame Skative sends to a relay. */
sealed interface ClientMessage {

    /** The JSON array a relay expects, ready to put on the socket. */
    fun encode(): String

    /** `["EVENT", <event>]` -- publish. */
    data class Event(val event: NostrEvent) : ClientMessage {
        override fun encode(): String = buildJsonArray {
            add("EVENT")
            add(event.toJson())
        }.toString()
    }

    /** `["REQ", <subscription-id>, <filter>...]` -- subscribe. */
    data class Req(val subscriptionId: String, val filters: List<Filter>) : ClientMessage {
        constructor(subscriptionId: String, vararg filters: Filter) : this(subscriptionId, filters.toList())

        init {
            require(subscriptionId.isNotEmpty() && subscriptionId.length <= 64) {
                "NIP-01 subscription ids are 1..64 characters"
            }
            require(filters.isNotEmpty()) { "a REQ carries at least one filter" }
        }

        override fun encode(): String = buildJsonArray {
            add("REQ")
            add(subscriptionId)
            filters.forEach { add(it.toJson()) }
        }.toString()
    }

    /** `["CLOSE", <subscription-id>]` -- unsubscribe. */
    data class Close(val subscriptionId: String) : ClientMessage {
        override fun encode(): String = buildJsonArray {
            add("CLOSE")
            add(subscriptionId)
        }.toString()
    }

    /** `["AUTH", <signed kind 22242 event>]` -- NIP-42 answer to a challenge. */
    data class Auth(val event: NostrEvent) : ClientMessage {
        override fun encode(): String = buildJsonArray {
            add("AUTH")
            add(event.toJson())
        }.toString()
    }
}

/**
 * A frame a relay sends back.
 *
 * [parse] never throws. Everything on this path arrives from a socket a
 * stranger operates, and a client that dies on one malformed frame is a client
 * a relay can kill at will; an unrecognised or broken frame is dropped instead.
 */
sealed interface RelayMessage {

    data class Event(val subscriptionId: String, val event: NostrEvent) : RelayMessage
    data class Ok(val eventId: String, val accepted: Boolean, val message: String) : RelayMessage
    data class Eose(val subscriptionId: String) : RelayMessage
    data class Closed(val subscriptionId: String, val message: String) : RelayMessage
    data class Notice(val message: String) : RelayMessage
    data class Auth(val challenge: String) : RelayMessage

    companion object {
        /** Returns null for anything that is not a frame this client understands. */
        fun parse(text: String): RelayMessage? = try {
            val array = JSON.parseToJsonElement(text) as? JsonArray
            when (array?.firstOrNull()?.jsonPrimitive?.content) {
                "EVENT" -> Event(
                    subscriptionId = array[1].jsonPrimitive.content,
                    event = NostrEvent.fromJson(array[2].jsonObject),
                )
                "OK" -> Ok(
                    eventId = array[1].jsonPrimitive.content,
                    accepted = array[2].jsonPrimitive.boolean,
                    message = array.getOrNull(3)?.jsonPrimitive?.content ?: "",
                )
                "EOSE" -> Eose(array[1].jsonPrimitive.content)
                "CLOSED" -> Closed(array[1].jsonPrimitive.content, array.getOrNull(2)?.jsonPrimitive?.content ?: "")
                "NOTICE" -> Notice(array[1].jsonPrimitive.content)
                "AUTH" -> Auth(array[1].jsonPrimitive.content)
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }
}

/** Encodes a relay frame, for the fake relays the tests stand up. */
fun RelayMessage.encode(): String = when (this) {
    is RelayMessage.Event -> buildJsonArray { add("EVENT"); add(subscriptionId); add(event.toJson()) }
    is RelayMessage.Ok -> buildJsonArray { add("OK"); add(eventId); add(JsonPrimitive(accepted)); add(message) }
    is RelayMessage.Eose -> buildJsonArray { add("EOSE"); add(subscriptionId) }
    is RelayMessage.Closed -> buildJsonArray { add("CLOSED"); add(subscriptionId); add(message) }
    is RelayMessage.Notice -> buildJsonArray { add("NOTICE"); add(message) }
    is RelayMessage.Auth -> buildJsonArray { add("AUTH"); add(challenge) }
}.toString()

/** Parses a client frame, for the same reason. Never throws. */
fun parseClientMessage(text: String): ClientMessage? = try {
    val array = JSON.parseToJsonElement(text) as? JsonArray
    when (array?.firstOrNull()?.jsonPrimitive?.content) {
        "EVENT" -> ClientMessage.Event(NostrEvent.fromJson(array[1].jsonObject))
        "REQ" -> ClientMessage.Req(
            subscriptionId = array[1].jsonPrimitive.content,
            filters = array.drop(2).map { Filter.fromJson(it.jsonObject) },
        )
        "CLOSE" -> ClientMessage.Close(array[1].jsonPrimitive.content)
        "AUTH" -> ClientMessage.Auth(NostrEvent.fromJson(array[1].jsonObject))
        else -> null
    }
} catch (_: Exception) {
    null
}

/** Whether [event] satisfies this filter, for in-memory relays and local queries. */
fun Filter.matches(event: NostrEvent): Boolean {
    if (ids != null && event.id !in ids) return false
    if (authors != null && event.pubkey !in authors) return false
    if (kinds != null && event.kind !in kinds) return false
    if (since != null && event.createdAt < since) return false
    if (until != null && event.createdAt > until) return false
    for ((name, wanted) in tags) {
        val present = event.tags.filter { it.size >= 2 && it[0] == name }.map { it[1] }
        if (present.none { it in wanted }) return false
    }
    return true
}
