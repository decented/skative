package dev.forgesworn.skative.net

import android.util.Log
import dev.forgesworn.skative.BuildConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * A debug-build log of the REQs sent to relays, for the device check that
 * every `#g` (geohash prefix) leaving the phone is at most 4 characters.
 *
 * Privacy: a line names only the subscription id, the kinds and the `#g`
 * values. Never authors, `#p`, content or any other tag -- the formatter
 * does not read them, so they cannot leak by a later edit to the log call.
 */
object RelayReqLog {
    const val TAG = "RelayReq"

    /** Logs [frame] if it is a REQ; a no-op outside debug builds. */
    fun log(frame: String) {
        if (!BuildConfig.DEBUG) return
        val line = describe(frame) ?: return
        runCatching { Log.d(TAG, line) }
    }

    /**
     * `sub=<id> kinds=[..] #g=[..]` for each filter of a REQ frame, or null
     * if [frame] is not a well-formed REQ.
     */
    fun describe(frame: String): String? {
        val array = runCatching { Json.parseToJsonElement(frame) as? JsonArray }.getOrNull() ?: return null
        if (array.size < 2 || (array[0] as? JsonPrimitive)?.contentOrNull != "REQ") return null
        val subId = (array[1] as? JsonPrimitive)?.contentOrNull ?: return null
        val filters = array.drop(2).filterIsInstance<JsonObject>()
        val parts = filters.map { filter ->
            "kinds=${values(filter, "kinds")} #g=${values(filter, "#g")}"
        }
        return "sub=$subId " + parts.joinToString(" | ")
    }

    private fun values(filter: JsonObject, key: String): List<String> =
        (filter[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
}
