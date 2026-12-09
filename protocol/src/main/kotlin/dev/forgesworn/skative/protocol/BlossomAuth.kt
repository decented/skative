package dev.forgesworn.skative.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.bouncycastle.crypto.digests.SHA256Digest
import java.io.InputStream
import java.util.Base64

/** The Blossom operation an authorisation token is good for. */
enum class BlossomVerb(val tagValue: String) {
    UPLOAD("upload"),
    GET("get"),
    LIST("list"),
    DELETE("delete"),
    ;

    companion object {
        fun fromTag(value: String?): BlossomVerb? = entries.firstOrNull { it.tagValue == value }
    }
}

/**
 * Blossom BUD-01 authorisation: the kind 24242 event that rides in an
 * `Authorization: Nostr <base64>` header (decisions v0.2 section 6).
 *
 * A token names one operation, the blob hashes it covers, and an expiry. It is
 * minted per request and short-lived: a Blossom server is somebody else's
 * machine, and a long-lived token that leaks is a standing grant to upload or
 * delete under the user's identity.
 *
 * The header body is **standard** base64, not base64url, which is what BUD-01
 * specifies and what every reference implementation emits.
 */
object BlossomAuth {

    const val KIND: Int = SkativeKinds.BLOSSOM_AUTH

    /** The header scheme prefix. */
    const val SCHEME: String = "Nostr"

    /**
     * Default lifetime. Inside the five minutes servers commonly cap at, with
     * room for clock skew at the server's end so a token minted at the edge of
     * a second is never seen as over-long.
     */
    const val DEFAULT_LIFETIME_SECONDS: Long = 240

    /** The ceiling a token is clamped to. */
    const val MAX_LIFETIME_SECONDS: Long = 300

    /**
     * The default server until a Signet-run one exists (decisions section 7).
     *
     * The same host the app uses -- `NetworkSettings.DEFAULT_BLOSSOM_SERVER`,
     * which is the setting a rider can change. This constant said
     * `blossom.primal.net` for months, which section 7 names but which cannot
     * host the Friends tier: it sniffs the bytes it is given and answers
     * `415 unsupported media type` for an AES-GCM blob, which has no file
     * signature at all. Nothing called it, so nothing broke -- it was a trap
     * set for whoever called it next.
     */
    const val DEFAULT_SERVER: String = "https://nostr.download"

    private val SHA256_HEX = Regex("^[0-9a-fA-F]{64}$")
    private val JSON = Json { ignoreUnknownKeys = true }

    /**
     * Builds the unsigned token.
     *
     * [reason] becomes the event content: a signer that shows the user what
     * they are approving has nothing else to show them, so it is required
     * rather than defaulted to empty.
     */
    fun build(
        verb: BlossomVerb,
        blobHashes: List<String>,
        reason: String,
        createdAt: Long = System.currentTimeMillis() / 1000,
        lifetimeSeconds: Long = DEFAULT_LIFETIME_SECONDS,
        /** Optional `server` tags, for servers that scope a token to themselves. */
        servers: List<String> = emptyList(),
    ): UnsignedEvent {
        require(blobHashes.isNotEmpty()) { "a Blossom token covers at least one blob" }
        blobHashes.forEach { require(SHA256_HEX.matches(it)) { "not a sha256 in hex: '$it'" } }
        val lifetime = lifetimeSeconds.coerceIn(1, MAX_LIFETIME_SECONDS)

        val tags = buildList {
            add(listOf("t", verb.tagValue))
            blobHashes.forEach { add(listOf("x", it.normaliseHex())) }
            servers.forEach { add(listOf("server", it)) }
            add(listOf("expiration", (createdAt + lifetime).toString()))
        }
        return UnsignedEvent(kind = KIND, createdAt = createdAt, tags = tags, content = reason)
    }

    /** Builds and signs a token. */
    suspend fun sign(
        signer: Signer,
        verb: BlossomVerb,
        blobHashes: List<String>,
        reason: String,
        createdAt: Long = System.currentTimeMillis() / 1000,
        lifetimeSeconds: Long = DEFAULT_LIFETIME_SECONDS,
        servers: List<String> = emptyList(),
    ): NostrEvent = signer.sign(build(verb, blobHashes, reason, createdAt, lifetimeSeconds, servers))

    /** The `Authorization` header value: `Nostr <standard-base64(event JSON)>`. */
    fun headerValue(event: NostrEvent): String =
        "$SCHEME ${Base64.getEncoder().encodeToString(event.toCompactJson().toByteArray(Charsets.UTF_8))}"

    /**
     * Reads a header back into an event. Returns null on anything malformed --
     * used by the tests, and by any future local Blossom node.
     */
    fun parseHeader(value: String): NostrEvent? = try {
        val trimmed = value.trim()
        if (!trimmed.startsWith("$SCHEME ", ignoreCase = true)) {
            null
        } else {
            val json = String(Base64.getDecoder().decode(trimmed.substring(SCHEME.length + 1).trim()), Charsets.UTF_8)
            NostrEvent.fromJson(JSON.parseToJsonElement(json).jsonObject)
        }
    } catch (_: Exception) {
        null
    }

    /**
     * sha256 of a stream, in hex.
     *
     * Streamed in 64 KiB blocks rather than read whole: a clip is tens of
     * megabytes and this runs on a phone. The stream is not closed -- the
     * caller owns it, and closing someone else's stream inside a hashing helper
     * is a surprise.
     */
    fun sha256(input: InputStream, bufferSize: Int = 64 * 1024): String {
        val digest = SHA256Digest()
        val buffer = ByteArray(bufferSize)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read > 0) digest.update(buffer, 0, read)
        }
        val out = ByteArray(digest.digestSize)
        digest.doFinal(out, 0)
        return out.toHex()
    }

    fun sha256(bytes: ByteArray): String = Digests.sha256(bytes).toHex()

    /**
     * The canonical Blossom location for a blob: `https://host/<sha256>.<ext>`.
     *
     * Blossom addresses a blob by its hash, so the same blob has the same path
     * on every server -- which is what makes the mirror-and-reverify step in
     * the release publisher, and the Friends-tier fallback, possible at all.
     */
    fun blobUrl(server: String, sha256: String, extension: String? = null): String {
        require(SHA256_HEX.matches(sha256)) { "not a sha256 in hex: '$sha256'" }
        val base = server.trim().trimEnd('/')
        val suffix = extension?.trim()?.trimStart('.')?.takeIf { it.isNotEmpty() }?.let { ".$it" } ?: ""
        return "$base/${sha256.normaliseHex()}$suffix"
    }

    /** The hash a Blossom URL addresses, or null if it does not address one. */
    fun hashFromUrl(url: String): String? {
        val last = url.substringAfterLast('/').substringBefore('?').substringBefore('#')
        val hash = last.substringBefore('.')
        return if (SHA256_HEX.matches(hash)) hash.normaliseHex() else null
    }

    /**
     * The server a blob URL is on: everything [blobUrl] put before the hash.
     *
     * A BUD-02 delete has to reach the host that actually holds the bytes, and
     * the only record of which host that was is the url the upload came back
     * with -- the rider may have pointed Settings somewhere else since. A
     * DELETE sent to the wrong server answers 404, which Blossom reads as "the
     * blob is not here", so the request would complete and the clip would stay
     * up for ever.
     *
     * Null for anything that is not an http(s) url addressing a sha256, which
     * is the caller's cue to fall back to the configured server.
     */
    fun serverFromUrl(url: String): String? {
        if (hashFromUrl(url) == null) return null
        val base = url.trim().substringBefore('?').substringBefore('#').substringBeforeLast('/')
        val scheme = listOf("https://", "http://").firstOrNull { base.startsWith(it, ignoreCase = true) }
            ?: return null
        return base.takeIf { it.length > scheme.length }
    }
}
