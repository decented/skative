package dev.forgesworn.skative.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * The in-person friend QR (decisions v0.2 section 5).
 *
 * The payload is **Signet's connections format**, not one of Skative's own, so
 * that a single scan works in both apps: `{pubkey, nonce, info}` as plain JSON.
 * Extra `info` fields Signet defines and Skative does not use (mobile, email,
 * address, child pubkeys) are tolerated on the way in and simply not surfaced.
 *
 * The payload is **cleartext**. Anything put in `info` is readable by anyone
 * who photographs the screen, which is why Skative puts only a display name
 * there. Show it on a trusted screen, in person -- which is the only way it is
 * meant to be used anyway.
 *
 * One scan does three things (section 5): adds the friend, records them as
 * present at the current session, and lets them witness-vouch on the spot.
 */
data class FriendQrPayload(
    val pubkey: String,
    /** 32 random bytes in hex, so two scans of the same person differ. */
    val nonce: String,
    /** The display name from `info.name`, if the scanned app sent one. */
    val name: String? = null,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("pubkey", pubkey)
        put("nonce", nonce)
        if (name != null) {
            put("info", buildJsonObject { put("name", name) })
        }
    }

    /** The exact string to put in the QR code. */
    fun encode(): String = toJson().toString()

    companion object {
        private val HEX64 = Regex("^[0-9a-fA-F]{64}$")
        private val HEX = Regex("^[0-9a-fA-F]+$")
        private const val MAX_NAME_LENGTH = 256
        private const val MAX_PAYLOAD_LENGTH = 8192

        private val JSON = Json { ignoreUnknownKeys = true }

        /** A payload for this identity, with a fresh nonce. */
        fun create(pubkeyHex: String, name: String? = null): FriendQrPayload = FriendQrPayload(
            pubkey = pubkeyHex.normaliseHex(),
            nonce = Entropy.bytes(32).toHex(),
            name = name?.take(MAX_NAME_LENGTH),
        )

        /**
         * Parses a scanned payload. Returns null for anything malformed and
         * never throws: this string comes off a camera pointed at a stranger's
         * screen.
         */
        fun parse(text: String): FriendQrPayload? = try {
            if (text.length > MAX_PAYLOAD_LENGTH) {
                null
            } else {
                val json = JSON.parseToJsonElement(text) as? JsonObject
                val pubkey = json?.get("pubkey")?.jsonPrimitive?.content
                val nonce = json?.get("nonce")?.jsonPrimitive?.content
                if (pubkey == null || !HEX64.matches(pubkey)) {
                    null
                } else if (nonce == null || nonce.length !in 32..128 || !HEX.matches(nonce)) {
                    null
                } else {
                    FriendQrPayload(
                        pubkey = pubkey.normaliseHex(),
                        nonce = nonce.lowercase(),
                        name = (json["info"] as? JsonObject)?.get("name")?.jsonPrimitive?.content
                            ?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_NAME_LENGTH),
                    )
                }
            }
        } catch (_: Exception) {
            null
        }
    }
}

/** Encoding and key agreement for the in-person friend QR. */
object FriendQr {

    /**
     * The Signet connections shared secret: sha256 of the x coordinate of the
     * ECDH point.
     *
     * Deliberately not libsecp's own `ecdh`, which hashes the *compressed*
     * point (prefix byte included) and would give a different answer from
     * Signet's for the same pair of keys. Nostr keys are x-only, so the peer's
     * key is lifted to the even-y point before multiplying, per BIP-340 -- both
     * sides do the same, which is what makes the result symmetric.
     */
    fun sharedSecret(secretKey: ByteArray, peerPubkeyHex: String): String =
        Digests.sha256(Schnorr.sharedPointX(secretKey, peerPubkeyHex.hexToBytes())).toHex()

    /** The shared secret with the sender of a scanned payload. */
    fun sharedSecret(secretKey: ByteArray, payload: FriendQrPayload): String =
        sharedSecret(secretKey, payload.pubkey)
}
