package dev.forgesworn.skative.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * NIP-46 wire types: the two pairing URIs and the JSON-RPC-shaped envelopes
 * that travel NIP-44-encrypted inside kind 24133 events.
 *
 * Everything here is a pure function over strings. The session -- relays,
 * subscriptions, pending requests -- lives in [Nip46Client].
 *
 * Every parser is bounded before it parses and returns null rather than
 * throwing. Both URIs arrive from a QR code a stranger can print, and the
 * envelopes arrive from a relay; an oversized blob is a parse-time denial of
 * service and a malformed one must not take the app down.
 */
object Nip46 {

    /** The kind both requests and responses ride in. */
    const val KIND: Int = SkativeKinds.NIP46

    /** The methods Skative needs from a bunker (decisions v0.2 section 5). */
    const val METHOD_CONNECT = "connect"
    const val METHOD_GET_PUBLIC_KEY = "get_public_key"
    const val METHOD_SIGN_EVENT = "sign_event"
    const val METHOD_NIP44_ENCRYPT = "nip44_encrypt"
    const val METHOD_NIP44_DECRYPT = "nip44_decrypt"
    const val METHOD_PING = "ping"

    /**
     * The response result a signer returns when it needs the user to visit a
     * URL before it will answer. The real response follows later under the same
     * request id, so the pending request is left waiting rather than failed.
     */
    const val RESULT_AUTH_URL = "auth_url"

    /** The client name Skative announces in a `nostrconnect://` URI. */
    const val CLIENT_NAME = "Skative"

    /**
     * What Skative asks for up front: signing its own kinds plus the NIP-44
     * calls the Friends tier needs. Asking narrowly means a user approving once
     * is not approving arbitrary future signing.
     */
    val DEFAULT_PERMS: List<String> = listOf(
        "get_public_key",
        "nip44_encrypt",
        "nip44_decrypt",
        "sign_event:${SkativeKinds.CLAIM}",
        "sign_event:${SkativeKinds.VOUCH}",
        "sign_event:${SkativeKinds.BLOSSOM_AUTH}",
        "sign_event:${SkativeKinds.SEAL}",
        "sign_event:${SkativeKinds.GIFT_WRAP}",
        "sign_event:0",
        "sign_event:30078", // Encrypted contacts invite requests, signed by the logged-in identity.
        "sign_event:$KEY_PROOF_KIND", // The pairing's proof of key, never published.
    )

    /**
     * The kind of the challenge a newly paired signer signs to prove it holds
     * the key it named in `get_public_key` (NIP-42's auth kind: ephemeral, and
     * bound by its `relay` tag to a relay that does not exist, so no relay
     * would ever take it as a login).
     */
    const val KEY_PROOF_KIND: Int = 22242

    /** The `relay` tag of [keyProofChallenge]: not a relay URL, on purpose. */
    const val KEY_PROOF_RELAY: String = "skative:pairing-proof"

    /**
     * A fresh, never-published event for a newly paired signer to sign. Only
     * the key named by `get_public_key` can produce a valid signature over a
     * challenge it has never seen, which is what makes the pairing more than
     * the signer's word.
     */
    fun keyProofChallenge(
        nowSeconds: Long = System.currentTimeMillis() / 1000,
        challenge: String = Entropy.bytes(32).toHex(),
    ): UnsignedEvent = UnsignedEvent(
        kind = KEY_PROOF_KIND,
        createdAt = nowSeconds,
        tags = listOf(listOf("relay", KEY_PROOF_RELAY), listOf("challenge", challenge)),
        content = "",
    )

    private val PUBKEY_HEX = Regex("^[0-9a-fA-F]{64}$")

    /** A `get_public_key` result as a lower-case pubkey, or null if it is not one. */
    fun parseUserPubkey(result: String): String? = result.takeIf { PUBKEY_HEX.matches(it) }?.lowercase()

    private const val MAX_URI_LENGTH = 8192
    private const val MAX_ENVELOPE_LENGTH = 262_144
    private const val MAX_PARAMS = 16

    private val HEX64 = Regex("^[0-9a-fA-F]{64}$")
    private val JSON = Json { ignoreUnknownKeys = true }

    // ---- URIs ----------------------------------------------------------

    /**
     * `bunker://<remote-signer-pubkey>?relay=...&relay=...&secret=...`, the
     * token a bunker (My Signet, Amber, nsecbunker) hands the user to paste in.
     */
    data class BunkerUri(
        val remoteSignerPubkey: String,
        val relays: List<String>,
        val secret: String? = null,
    ) {
        fun toUri(): String {
            val query = buildList {
                relays.forEach { add("relay=${encode(it)}") }
                secret?.let { add("secret=${encode(it)}") }
            }.joinToString("&")
            return if (query.isEmpty()) "bunker://$remoteSignerPubkey" else "bunker://$remoteSignerPubkey?$query"
        }
    }

    /**
     * `nostrconnect://<client-pubkey>?relay=...&secret=...&name=...&perms=...`,
     * the QR Skative shows for Signet to scan.
     *
     * The secret is not optional here even though the NIP calls it so for
     * `bunker://`: in the client-initiated direction the connect response's
     * author is the only thing identifying the bunker, so without a secret to
     * check, any relay watcher could answer first and become the signer.
     */
    data class NostrConnectUri(
        val clientPubkey: String,
        val relays: List<String>,
        val secret: String,
        val name: String = CLIENT_NAME,
        val perms: List<String> = DEFAULT_PERMS,
        val url: String? = null,
        val image: String? = null,
    ) {
        fun toUri(): String {
            val query = buildList {
                relays.forEach { add("relay=${encode(it)}") }
                add("secret=${encode(secret)}")
                if (perms.isNotEmpty()) add("perms=${encode(perms.joinToString(","))}")
                add("name=${encode(name)}")
                url?.let { add("url=${encode(it)}") }
                image?.let { add("image=${encode(it)}") }
            }.joinToString("&")
            return "nostrconnect://$clientPubkey?$query"
        }
    }

    fun parseBunkerUri(uri: String): BunkerUri? {
        val (pubkey, params) = splitUri(uri, "bunker://") ?: return null
        val relays = params["relay"].orEmpty().filter { it.isNotBlank() }.distinct()
        if (relays.isEmpty()) return null
        val secret = params["secret"]?.firstOrNull()?.takeIf { it.isNotBlank() }
        return BunkerUri(pubkey, relays, secret)
    }

    fun parseNostrConnectUri(uri: String): NostrConnectUri? {
        val (pubkey, params) = splitUri(uri, "nostrconnect://") ?: return null
        val relays = params["relay"].orEmpty().filter { it.isNotBlank() }.distinct()
        if (relays.isEmpty()) return null
        val secret = params["secret"]?.firstOrNull()?.takeIf { it.isNotBlank() } ?: return null
        val perms = params["perms"]?.firstOrNull()
            ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
            .orEmpty()
        return NostrConnectUri(
            clientPubkey = pubkey,
            relays = relays,
            secret = secret,
            name = params["name"]?.firstOrNull()?.takeIf { it.isNotBlank() } ?: CLIENT_NAME,
            perms = perms,
            url = params["url"]?.firstOrNull()?.takeIf { it.isNotBlank() },
            image = params["image"]?.firstOrNull()?.takeIf { it.isNotBlank() },
        )
    }

    private fun splitUri(uri: String, scheme: String): Pair<String, Map<String, List<String>>>? {
        if (uri.length > MAX_URI_LENGTH) return null
        if (!uri.startsWith(scheme, ignoreCase = true)) return null
        val rest = uri.substring(scheme.length)
        val questionMark = rest.indexOf('?')
        val pubkey = (if (questionMark < 0) rest else rest.substring(0, questionMark)).trim().trimEnd('/')
        if (!HEX64.matches(pubkey)) return null
        val query = if (questionMark < 0) "" else rest.substring(questionMark + 1)
        val params = mutableMapOf<String, MutableList<String>>()
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val equals = pair.indexOf('=')
            val key = if (equals < 0) pair else pair.substring(0, equals)
            val value = if (equals < 0) "" else decode(pair.substring(equals + 1))
            params.getOrPut(key.lowercase()) { mutableListOf() }.add(value)
        }
        return pubkey.lowercase() to params
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun decode(value: String): String =
        runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)

    // ---- Envelopes -----------------------------------------------------

    data class Request(val id: String, val method: String, val params: List<String>) {
        fun encode(): String = buildJsonObject {
            put("id", id)
            put("method", method)
            put("params", buildJsonArray { params.forEach { add(it) } })
        }.toString()
    }

    data class Response(val id: String, val result: String? = null, val error: String? = null) {
        /** True when the signer is asking the user to authorise out of band. */
        val isAuthChallenge: Boolean get() = result == RESULT_AUTH_URL

        fun encode(): String = buildJsonObject {
            put("id", id)
            result?.let { put("result", it) }
            error?.let { put("error", it) }
        }.toString()
    }

    fun parseRequest(content: String): Request? = try {
        if (content.length > MAX_ENVELOPE_LENGTH) null else {
            val json = JSON.parseToJsonElement(content) as? JsonObject
            val id = json?.get("id")?.jsonPrimitive?.content
            val method = json?.get("method")?.jsonPrimitive?.content
            val params = (json?.get("params") as? JsonArray)?.map { it.jsonPrimitive.content }
            if (id == null || method == null || params == null || params.size > MAX_PARAMS) {
                null
            } else {
                Request(id, method, params)
            }
        }
    } catch (_: Exception) {
        null
    }

    fun parseResponse(content: String): Response? = try {
        if (content.length > MAX_ENVELOPE_LENGTH) null else {
            val json = JSON.parseToJsonElement(content) as? JsonObject
            val id = json?.get("id")?.jsonPrimitive?.content
            if (id == null) {
                null
            } else {
                Response(
                    id = id,
                    result = json["result"]?.jsonPrimitive?.contentOrNullSafe(),
                    error = json["error"]?.jsonPrimitive?.contentOrNullSafe(),
                )
            }
        }
    } catch (_: Exception) {
        null
    }

    /** A random 128-bit request id, and the same generator the pairing secret uses. */
    fun randomId(): String = Entropy.bytes(16).toHex()

    /** The `sign_event` parameter: the unsigned template as a JSON string. */
    fun signEventParam(unsigned: UnsignedEvent): String = unsigned.toTemplateJson().toString()

    /** Parses a signer's `sign_event` result back into a verified event. */
    fun parseSignedEvent(result: String): NostrEvent? = try {
        val event = NostrEvent.fromJson(JSON.parseToJsonElement(result) as JsonObject)
        if (event.verify()) event else null
    } catch (_: Exception) {
        null
    }
}

private fun kotlinx.serialization.json.JsonPrimitive.contentOrNullSafe(): String? =
    if (this is kotlinx.serialization.json.JsonNull) null else content
