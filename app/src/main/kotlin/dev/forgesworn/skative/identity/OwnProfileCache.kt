package dev.forgesworn.skative.identity

import dev.forgesworn.skative.protocol.Events
import dev.forgesworn.skative.protocol.NostrEvent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * The newest kind 0 this phone has seen for each rider who logs in on it,
 * whole: content, `created_at` and signature.
 *
 * A profile edit carries only the fields the rider changed and is merged onto
 * the rider's current profile just before signing. Relays alone cannot be
 * trusted to supply that profile: a relay that is slow may be the only one
 * holding it, and a relay that answers may hold an older copy than the one
 * this phone last published (an edit accepted by one relay that has since
 * gone quiet). Either way, merging onto what the relays said would wipe or
 * revert fields the rider did not touch. So every kind 0 the app sees for the
 * rider -- the handle step's read, every lookup, every publish of our own a
 * relay accepted -- is offered here, and the newest by `created_at` is kept.
 */
class OwnProfileCache(private val store: KeyValueStore) {

    private val lock = Any()

    /**
     * The newest kind 0 seen for [pubkey], or null when none has been -- or
     * when the one held is dated more than [MAX_FUTURE_SECONDS] past [now]
     * (seconds), because the phone's clock has gone back since.
     */
    fun newest(pubkey: String, now: Long = System.currentTimeMillis() / 1000): NostrEvent? = synchronized(lock) {
        val stored = store.getString(key(pubkey)) ?: return null
        runCatching { NostrEvent.fromJson(Json.parseToJsonElement(stored)) }.getOrNull()
            ?.takeIf { usable(it, now) && it.pubkey.equals(pubkey, ignoreCase = true) }
    }

    /**
     * Keeps [event] if it is a usable kind 0 newer than the one held for its
     * author. Never one dated more than [MAX_FUTURE_SECONDS] past [now]: held,
     * it would be the base of every edit and every edit would wait on it.
     */
    fun offer(event: NostrEvent, now: Long = System.currentTimeMillis() / 1000) = synchronized(lock) {
        if (!usable(event, now)) return
        val current = newest(event.pubkey, now)
        if (current == null || newerThan(event, current)) store.putString(key(event.pubkey), event.toJson().toString())
    }

    private fun usable(event: NostrEvent, now: Long): Boolean =
        event.kind == 0 && !inFuture(event, now) &&
            runCatching { Json.parseToJsonElement(event.content) is JsonObject }.getOrDefault(false) &&
            Events.verify(event)

    private fun key(pubkey: String) = "identity.profile.newest.${pubkey.lowercase()}"

    companion object {
        /** How far past the phone's clock a profile may be dated and still be used: NIP-01's usual relay leeway. */
        const val MAX_FUTURE_SECONDS: Long = 300

        fun inFuture(event: NostrEvent, now: Long): Boolean = event.createdAt > now + MAX_FUTURE_SECONDS

        /** NIP-01's order for two versions of one replaceable event: later `created_at`, then lower id. */
        fun newerThan(a: NostrEvent, b: NostrEvent): Boolean =
            a.createdAt > b.createdAt || (a.createdAt == b.createdAt && a.id < b.id)

        /** One held in memory, for a publisher built without the app's (a test). */
        fun inMemory(): OwnProfileCache = OwnProfileCache(object : KeyValueStore {
            private val values = mutableMapOf<String, String>()
            override fun getString(key: String): String? = values[key]
            override fun putString(key: String, value: String?) {
                if (value == null) values.remove(key) else values[key] = value
            }
        })
    }
}
