package dev.forgesworn.skative.identity

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The edit is a patch, not a stale copy of all the identity's metadata. Null removes a field. */
internal fun mergeProfileChanges(content: String, changes: JsonObject): String {
    val existing = Json.parseToJsonElement(content) as? JsonObject
        ?: throw IllegalArgumentException("profile content must be an object")
    return JsonObject(existing.toMutableMap().apply {
        changes.forEach { (field, value) ->
            if (value == kotlinx.serialization.json.JsonNull) remove(field) else put(field, value)
        }
    }).toString()
}

internal fun skateHandleChanges(handle: String): JsonObject = buildJsonObject {
    require(handle.isNotBlank())
    put("name", handle.trim())
    put("display_name", handle.trim())
}

/** Compare the draft with its loaded baseline; untouched fields must not overwrite later remote edits. */
internal fun editedProfileFields(savedName: String?, savedNip05: String?, name: String, nip05: String): JsonObject = buildJsonObject {
    if (name.trim() != savedName.orEmpty()) {
        val value = name.trim().takeIf { it.isNotEmpty() }?.let { kotlinx.serialization.json.JsonPrimitive(it) }
            ?: kotlinx.serialization.json.JsonNull
        put("name", value)
        put("display_name", value)
    }
    if (nip05.trim() != savedNip05.orEmpty()) {
        put("nip05", nip05.trim().takeIf { it.isNotEmpty() }?.let { kotlinx.serialization.json.JsonPrimitive(it) }
            ?: kotlinx.serialization.json.JsonNull)
    }
}

/** Same-second edits must supersede their base. A far-future base waits rather than extending its timestamp. */
internal fun profileEditTimestamp(now: Long, latest: Long?): Long? = when {
    latest == null -> now
    latest > now + OwnProfileCache.MAX_FUTURE_SECONDS -> null
    else -> maxOf(now, latest + 1)
}
