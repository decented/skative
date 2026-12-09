package dev.forgesworn.skative.identity

import dev.forgesworn.skative.data.EveryoneFeedSync
import dev.forgesworn.skative.net.FirstQueryResult
import dev.forgesworn.skative.protocol.Events
import dev.forgesworn.skative.protocol.NostrEvent
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * The name the skate-handle step offers a new login.
 *
 * [personaName] is the name My Signet handed over in a Sign in with Signet
 * answer ([personaNameFor]); it wins over the public profile, because it is
 * the name the rider chose for this persona. A QR pairing carries no name, so
 * then it is the public profile's display name, then its name.
 */
internal fun suggestedSkateHandle(profile: NostrEvent?, personaName: String? = null, now: Long): String? =
    personaName?.trim()?.takeIf { it.isNotEmpty() }
        ?: profile?.let { EveryoneFeedSync.parseProfile(it, now).displayName }

/**
 * The persona name remembered with the pairing, if that pairing is the one
 * [activePubkey] is logged in as. A name stored for any other identity is
 * never offered: it is somebody else's.
 */
internal fun personaNameFor(connection: SignetConnection?, activePubkey: String?): String? {
    if (connection == null || activePubkey == null) return null
    if (!connection.remotePubkey.equals(activePubkey, ignoreCase = true)) return null
    return connection.personaName
}

/**
 * What the box holds after a suggestion [suggestion] arrives, possibly after
 * the screen has shown: it fills only if the rider has not typed anything.
 * Clearing the box counts as typing -- an emptied box is the rider's answer.
 */
internal fun handleAfterSuggestion(current: String, typed: Boolean, suggestion: String?): String =
    if (typed || suggestion.isNullOrBlank()) current else suggestion

/** How long the handle step's profile lookup is patient, and how often it asks. */
internal data class HandleLookupSchedule(
    val firstReadyMillis: Long = 8_000,
    val laterReadyMillis: Long = 15_000,
    val queryMillis: Long = 6_000,
    val pauseMillis: Long = 2_000,
    val attempts: Int = 3,
)

/**
 * Finds the profile the handle step prefills from.
 *
 * Earlier this was one wait of up to 5 s for the relay pool and one 5 s query
 * of every relay, so a pool that was slow to connect, or a relay that only
 * connected after the first one was ready, gave an empty box on 2026-10-01
 * though a kind 0 with the name existed. Now:
 *
 * 1. [cache] ([OwnProfileCache]) is read first, and a profile with a name in
 *    it ends the lookup.
 * 2. Otherwise up to [HandleLookupSchedule.attempts] rounds: wait for the
 *    pool (longer after the first), then ask every connected relay and take
 *    the first kind 0 any of them returns. A round that finds nothing waits a
 *    moment and asks again, since more relays may be connected by then.
 *
 * Every step is logged, and never beyond whether a name is present.
 */
internal suspend fun lookupProfileForHandle(
    pubkey: String,
    cache: OwnProfileCache?,
    awaitReady: suspend (timeoutMillis: Long) -> Boolean,
    queryFirst: suspend (timeoutMillis: Long, accept: (NostrEvent) -> Boolean) -> FirstQueryResult,
    now: Long,
    schedule: HandleLookupSchedule = HandleLookupSchedule(),
    elapsedMillis: () -> Long = System::currentTimeMillis,
    log: (String) -> Unit = ::logHandleLookup,
): NostrEvent? {
    val cached = cache?.newest(pubkey, now)
    if (cached != null) {
        val named = suggestedSkateHandle(cached, null, now) != null
        log("own-profile cache holds a profile, name present: $named")
        if (named) return cached
    }
    fun acceptable(event: NostrEvent) =
        event.kind == 0 && event.pubkey.equals(pubkey, ignoreCase = true) &&
            !OwnProfileCache.inFuture(event, now) &&
            runCatching { Json.parseToJsonElement(event.content) is JsonObject }.getOrDefault(false) &&
            Events.verify(event)

    for (attempt in 1..schedule.attempts) {
        if (attempt > 1) delay(schedule.pauseMillis)
        val waited = elapsedMillis()
        val ready = awaitReady(if (attempt == 1) schedule.firstReadyMillis else schedule.laterReadyMillis)
        log("attempt $attempt: relay pool ready: $ready, after ${elapsedMillis() - waited} ms")
        if (!ready) continue
        val asked = elapsedMillis()
        val result = queryFirst(schedule.queryMillis, ::acceptable)
        val event = result.event
        log(
            "attempt $attempt: asked ${result.queried.size} relays ${result.queried}, " +
                "kind 0 found: ${event != null}" + (result.from?.let { " from $it" } ?: "") +
                ", name present: ${event?.let { suggestedSkateHandle(it, null, now) != null } ?: false}" +
                ", took ${elapsedMillis() - asked} ms",
        )
        if (event != null) {
            cache?.offer(event, now)
            return event
        }
    }
    log("no kind 0 found after ${schedule.attempts} attempts")
    return cached
}

private fun logHandleLookup(message: String) {
    runCatching { android.util.Log.i("HandleLookup", message) }
}
