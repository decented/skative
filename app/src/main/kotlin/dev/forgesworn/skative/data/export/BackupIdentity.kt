package dev.forgesworn.skative.data.export

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Whose scrapbook a backup zip is: the pubkey the phone was logged in as.
 *
 * Only the pubkey. Skative holds no identity key (decisions v0.2 §45), so a
 * backup has none to carry, and restoring one means logging in with My Signet.
 *
 * Zips written by 0.3.x carry a `secretKeyHex` next to the pubkey. [parse]
 * reads past it and keeps nothing of it: nothing else in a backup is
 * encrypted to that key (content keys and friends' shared secrets are in the
 * manifest as they are), so there is nothing it would be needed to open.
 */
data class BackupIdentity(val pubkeyHex: String) {

    fun toJson(): JsonObject = buildJsonObject {
        put("pubkeyHex", pubkeyHex)
    }

    fun encode(): String = toJson().toString()

    fun encodeToBytes(): ByteArray = encode().toByteArray(Charsets.UTF_8)

    companion object {
        /** Where it sits in the zip. */
        const val ENTRY: String = "identity.json"

        private val HEX64 = Regex("^[0-9a-fA-F]{64}$")
        private val JSON = Json { ignoreUnknownKeys = true }

        /** Returns null for anything malformed; never throws. A secret key alongside is ignored. */
        fun parse(text: String?): BackupIdentity? = try {
            val json = text?.let { JSON.parseToJsonElement(it) as? JsonObject }
            val pubkey = json?.get("pubkeyHex")?.jsonPrimitive?.content
            if (pubkey == null || !HEX64.matches(pubkey)) null else BackupIdentity(pubkey.lowercase())
        } catch (_: Exception) {
            null
        }
    }
}
