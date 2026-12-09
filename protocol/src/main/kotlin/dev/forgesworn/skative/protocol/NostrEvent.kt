package dev.forgesworn.skative.protocol

import dev.forgesworn.skative.protocol.Digests
import dev.forgesworn.skative.protocol.Entropy
import dev.forgesworn.skative.protocol.Schnorr
import dev.forgesworn.skative.protocol.hexToBytes
import dev.forgesworn.skative.protocol.toHex
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

/**
 * A signed Nostr event, in the field order NIP-01 serialises and the KithMoot
 * wire format nests: kind, created_at, tags, content, pubkey, id, sig.
 */
data class NostrEvent(
    val kind: Int,
    val createdAt: Long,
    val tags: List<List<String>>,
    val content: String,
    val pubkey: String,
    val id: String,
    val sig: String,
) {
    /** The first value of the first tag with this name, or null. */
    fun tagValue(name: String): String? =
        tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)

    fun toJson(): JsonObject = buildJsonObject {
        put("kind", kind)
        put("created_at", createdAt)
        put("tags", tagsToJson(tags))
        put("content", content)
        put("pubkey", pubkey)
        put("id", id)
        put("sig", sig)
    }

    /** Compact JSON, byte-identical to what the TypeScript client publishes. */
    fun toCompactJson(): String = toJson().toString()

    companion object {
        /**
         * Parses a wire event. The three hex fields are lower-cased here, once:
         * NIP-01 says they are lower-case, and an upper-cased copy of the same
         * event used to be a second row everywhere a table was keyed by id --
         * a relay could double a vouch count by re-spelling the id. An event
         * whose *pubkey* was signed upper-case no longer verifies, which is
         * right: its id was computed over a pubkey no conforming client writes.
         */
        fun fromJson(json: JsonObject): NostrEvent = NostrEvent(
            kind = json.getValue("kind").jsonPrimitive.int,
            createdAt = json.getValue("created_at").jsonPrimitive.long,
            tags = tagsFromJson(json.getValue("tags").jsonArray),
            content = json.getValue("content").jsonPrimitive.content,
            pubkey = json.getValue("pubkey").jsonPrimitive.content.lowercase(),
            id = json.getValue("id").jsonPrimitive.content.lowercase(),
            sig = json.getValue("sig").jsonPrimitive.content.lowercase(),
        )

        fun fromJson(json: kotlinx.serialization.json.JsonElement): NostrEvent = fromJson(json.jsonObject)
    }
}

internal fun tagsToJson(tags: List<List<String>>): JsonArray = buildJsonArray {
    for (tag in tags) {
        add(buildJsonArray { for (value in tag) add(JsonPrimitive(value)) })
    }
}

internal fun tagsFromJson(tags: JsonArray): List<List<String>> =
    tags.map { tag -> tag.jsonArray.map { it.jsonPrimitive.content } }

/**
 * Event identity and signing. The id is sha256 over NIP-01's canonical
 * serialisation; the signature is BIP-340 over that id.
 */
object Events {

    fun canonicalSerialisation(
        pubkey: String,
        createdAt: Long,
        kind: Int,
        tags: List<List<String>>,
        content: String,
    ): String = buildJsonArray {
        add(0)
        add(pubkey)
        add(createdAt)
        add(kind)
        add(tagsToJson(tags))
        add(content)
    }.toString()

    fun eventId(
        pubkey: String,
        createdAt: Long,
        kind: Int,
        tags: List<List<String>>,
        content: String,
    ): String = Digests.sha256(
        canonicalSerialisation(pubkey, createdAt, kind, tags, content).toByteArray(Charsets.UTF_8),
    ).toHex()

    fun sign(
        secretKey: ByteArray,
        kind: Int,
        createdAt: Long,
        tags: List<List<String>>,
        content: String,
        auxRand: ByteArray = Entropy.bytes(32),
    ): NostrEvent {
        val pubkey = Schnorr.publicKeyHex(secretKey)
        val id = eventId(pubkey, createdAt, kind, tags, content)
        val sig = Schnorr.sign(id.hexToBytes(), secretKey, auxRand).toHex()
        return NostrEvent(kind, createdAt, tags, content, pubkey, id, sig)
    }

    /** Recomputes the id and checks the signature. Never throws. */
    fun verify(event: NostrEvent): Boolean = try {
        val id = eventId(event.pubkey, event.createdAt, event.kind, event.tags, event.content)
        // hexEquals, not ==: an event whose id is spelled in upper case is the
        // same event, and this is the last comparison of hex in the protocol
        // layer that did not say so (see Hex.kt). It fails safe either way,
        // but "safe" here means refusing a good event.
        id.hexEquals(event.id) &&
            Schnorr.verify(event.sig.hexToBytes(), id.hexToBytes(), event.pubkey.hexToBytes())
    } catch (_: Exception) {
        false
    }
}

/**
 * An event that has not been signed yet: the four fields a signer is handed.
 *
 * Deliberately carries no `pubkey`. The author is whoever ends up signing it,
 * which for a NIP-46 [RemoteSigner] is not known to the caller at build time,
 * and for a NIP-59 rumor is carried alongside rather than inside. Everything
 * that needs the author -- the id, the rumor serialisation -- takes it as an
 * argument.
 */
data class UnsignedEvent(
    val kind: Int,
    val createdAt: Long = System.currentTimeMillis() / 1000,
    val tags: List<List<String>> = emptyList(),
    val content: String = "",
) {
    /** NIP-01 event id for this template signed by [pubkey]. */
    fun id(pubkey: String): String = Events.eventId(pubkey, createdAt, kind, tags, content)

    /** The first value of the first tag with this name, or null. */
    fun tagValue(name: String): String? = tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)

    /** All values of every tag with this name. */
    fun tagValues(name: String): List<String> = tags.filter { it.size >= 2 && it[0] == name }.map { it[1] }

    /**
     * The `{kind, content, tags, created_at}` object a NIP-46 `sign_event`
     * takes as its single parameter.
     */
    fun toTemplateJson(): JsonObject = buildJsonObject {
        put("kind", kind)
        put("content", content)
        put("tags", tagsToJson(tags))
        put("created_at", createdAt)
    }

    /**
     * The NIP-59 rumor form: a full event object carrying `pubkey` and `id`
     * but no `sig`.
     */
    fun toRumorJson(pubkey: String): JsonObject = buildJsonObject {
        put("id", id(pubkey))
        put("pubkey", pubkey)
        put("created_at", createdAt)
        put("kind", kind)
        put("tags", tagsToJson(tags))
        put("content", content)
    }

    companion object {
        /** Parses either a `sign_event` template or a full event object. */
        fun fromJson(json: JsonObject): UnsignedEvent = UnsignedEvent(
            kind = json.getValue("kind").jsonPrimitive.int,
            createdAt = json.getValue("created_at").jsonPrimitive.long,
            tags = tagsFromJson(json.getValue("tags").jsonArray),
            content = json.getValue("content").jsonPrimitive.content,
        )

        /**
         * Parses a NIP-59 rumor into its template and its author. Requires the
         * `id`, when present, to match the recomputed one: a rumor is unsigned,
         * so the id is the only integrity check available before the seal's
         * author is compared against it.
         */
        fun rumorFromJson(json: JsonObject): Pair<UnsignedEvent, String> {
            val pubkey = json.getValue("pubkey").jsonPrimitive.content
            val rumor = fromJson(json)
            val declaredId = json["id"]?.jsonPrimitive?.content
            require(declaredId == null || declaredId == rumor.id(pubkey)) { "rumor id does not match its contents" }
            return rumor to pubkey
        }
    }
}

/** The signed event's own unsigned template, for re-verification and re-signing. */
fun NostrEvent.toUnsigned(): UnsignedEvent = UnsignedEvent(kind, createdAt, tags, content)

/** Recomputes the id and checks the signature. Never throws. */
fun NostrEvent.verify(): Boolean = Events.verify(this)
