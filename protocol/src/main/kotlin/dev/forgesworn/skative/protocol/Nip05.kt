package dev.forgesworn.skative.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLEncoder

/**
 * A NIP-05 internet identifier: `name@domain`.
 *
 * `_@domain` is the root identifier and is displayed as the bare domain, so
 * [parse] accepts both spellings and [display] gives the short one back.
 */
data class Nip05Address(val name: String, val domain: String) {

    /** The URL to GET. NIP-05 forbids following redirects from this endpoint. */
    fun wellKnownUrl(): String =
        "https://$domain/.well-known/nostr.json?name=${URLEncoder.encode(name, "UTF-8")}"

    /** `name@domain`, or just `domain` for the root identifier. */
    fun display(): String = if (name == Nip05.ROOT_NAME) domain else "$name@$domain"

    override fun toString(): String = display()
}

/**
 * NIP-05 parsing, with no networking in it.
 *
 * `:protocol` is pure JVM by design (decisions v0.2 section 10), so the HTTP
 * GET is `:app`'s job with OkHttp; everything either side of it -- what to ask
 * for, and what the answer means -- is here and unit-tested.
 *
 * NIP-05 is an *alias*, never an identity. Kenspeckle's ken tier pins the
 * pubkey on first use and keeps following that pubkey even if the domain later
 * answers with a different one (decisions section 5); this object only ever
 * hands back what the document said, and the pinning decision belongs to the
 * caller.
 */
object Nip05 {

    /** The local part that stands for the domain itself. */
    const val ROOT_NAME: String = "_"

    /** NIP-05 restricts the local part to these characters. */
    private val NAME = Regex("^[a-z0-9\\-_.]+$")
    private val DOMAIN = Regex("^[a-z0-9]([a-z0-9\\-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9\\-]*[a-z0-9])?)+$")
    private val HEX64 = Regex("^[0-9a-fA-F]{64}$")
    private const val MAX_LENGTH = 320
    private const val MAX_DOCUMENT_LENGTH = 1_048_576

    private val JSON = Json { ignoreUnknownKeys = true }

    /**
     * Parses `name@domain` or a bare `domain`. Returns null rather than
     * throwing; this comes from a text field a person typed.
     *
     * The local part is lower-cased before checking. NIP-05 defines the
     * allowed set as lower-case only, but people type their own address the
     * way they write it, and rejecting `Bob@example.com` would be pedantry
     * that reads to the user as a bug.
     */
    fun parse(identifier: String): Nip05Address? {
        val trimmed = identifier.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_LENGTH) return null

        val at = trimmed.lastIndexOf('@')
        val name = (if (at < 0) ROOT_NAME else trimmed.substring(0, at)).lowercase()
        val domain = (if (at < 0) trimmed else trimmed.substring(at + 1)).lowercase()

        if (name.isEmpty() || !NAME.matches(name)) return null
        if (!DOMAIN.matches(domain)) return null
        return Nip05Address(name, domain)
    }

    /** The well-known URL for an identifier, or null if it does not parse. */
    fun wellKnownUrl(identifier: String): String? = parse(identifier)?.wellKnownUrl()

    /**
     * The pubkey a `/.well-known/nostr.json` document gives for [name].
     *
     * Name lookup is case-insensitive on the local part, because servers
     * generated the file from whatever the user typed and some of them
     * capitalise. Returns null unless the value is a 64-character hex pubkey:
     * a document that answers with an npub, or with a name it was not asked
     * about, has not verified anything.
     */
    fun pubkeyFrom(document: String, name: String): String? = try {
        if (document.length > MAX_DOCUMENT_LENGTH) {
            null
        } else {
            val names = (JSON.parseToJsonElement(document) as? JsonObject)?.get("names")?.jsonObject
            val wanted = name.lowercase()
            names?.entries
                ?.firstOrNull { it.key.lowercase() == wanted }
                ?.value?.jsonPrimitive?.content
                ?.takeIf { HEX64.matches(it) }
                ?.normaliseHex()
        }
    } catch (_: Exception) {
        null
    }

    /** The pubkey for a whole identifier, checking the document answers it. */
    fun pubkeyFor(identifier: String, document: String): String? =
        parse(identifier)?.let { pubkeyFrom(document, it.name) }

    /**
     * The optional `relays` hint for [pubkey]. Empty when absent -- it is a
     * hint, and a missing one is not a failure.
     */
    fun relaysFor(document: String, pubkey: String): List<String> = try {
        if (document.length > MAX_DOCUMENT_LENGTH) {
            emptyList()
        } else {
            val relays = (JSON.parseToJsonElement(document) as? JsonObject)?.get("relays")?.jsonObject
            relays?.entries
                ?.firstOrNull { it.key.hexEquals(pubkey) }
                ?.value?.jsonArray
                ?.map { it.jsonPrimitive.content }
                ?.filter { it.isNotBlank() }
                .orEmpty()
        }
    } catch (_: Exception) {
        emptyList()
    }
}
