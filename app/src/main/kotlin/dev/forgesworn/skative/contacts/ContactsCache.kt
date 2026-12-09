package dev.forgesworn.skative.contacts

import dev.forgesworn.signet.contacts.StorageIo
import dev.forgesworn.signet.contacts.json.Json
import dev.forgesworn.signet.contacts.json.JsonArray
import dev.forgesworn.signet.contacts.json.JsonBool
import dev.forgesworn.signet.contacts.json.JsonNull
import dev.forgesworn.signet.contacts.json.JsonNumber
import dev.forgesworn.signet.contacts.json.JsonString
import dev.forgesworn.signet.contacts.json.JsonObject
import dev.forgesworn.signet.contacts.wire.ContactsState
import dev.forgesworn.signet.contacts.wire.PairingV2
import dev.forgesworn.signet.contacts.wire.emptyContactsState
import dev.forgesworn.signet.contacts.wire.parseProjection
import dev.forgesworn.skative.identity.KeyValueStore
import dev.forgesworn.skative.identity.KeyVault
import java.util.Base64

/** Account-scoped, Keystore-encrypted contacts, blocks, grants and invite capabilities. */
internal class ContactsCache(private val store: KeyValueStore, private val vault: KeyVault) {
    fun read(owner: String, key: String): String? {
        val raw = store.getString(owner + ":" + key) ?: return null
        val bytes = vault.unwrap(Base64.getDecoder().decode(raw))
        return try { bytes.toString(Charsets.UTF_8) } finally { bytes.fill(0) }
    }

    fun write(owner: String, key: String, value: String?) {
        val bytes = value?.toByteArray(Charsets.UTF_8)
        val encrypted = try { bytes?.let { Base64.getEncoder().encodeToString(vault.wrap(it)) } }
            finally { bytes?.fill(0) }
        store.putString(owner + ":" + key, encrypted)
    }

    fun storage(owner: String) = object : StorageIo {
        override suspend fun get(key: String) = read(owner, key)
        override suspend fun set(key: String, value: String) = write(owner, key, value)
    }

    fun restore(owner: String, pairing: PairingV2): ContactsState {
        val raw = read(owner, "snapshot") ?: error("Missing saved blocks")
        return parseCachedState(raw, pairing)
    }
}

internal fun parseCachedState(raw: String, pairing: PairingV2): ContactsState {
    val obj = Json.parse(raw) as? JsonObject ?: error("Unreadable contacts")
    require((obj["grantId"] as? JsonString)?.value == pairing.grantId)
    val rawProjection = obj["projection"]
    val projection = if (rawProjection == null || rawProjection == JsonNull) null
        else parseProjection(rawProjection) ?: error("Unreadable projection")
    require(projection == null || (projection.grantId == pairing.grantId &&
        projection.scopes.all { it in pairing.grantedCapabilities } &&
        projection.expiresAt - projection.issuedAt <= pairing.maxStalenessSeconds))
    val blocked = (obj["blockedPubkeys"] as? JsonArray)?.items ?: error("Unreadable blocks")
    val keys = blocked.map { (it as? JsonString)?.value?.takeIf { s -> Regex("^[0-9a-f]{64}$").matches(s) } ?: error("Unreadable block") }
    return ContactsState(pairing.grantId, projection, (obj["receivedAt"] as? JsonNumber)?.value?.toLong() ?: 0, keys, (obj["revoked"] as? JsonBool)?.value == true)
}
