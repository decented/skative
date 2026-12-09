package dev.forgesworn.skative.identity

import dev.forgesworn.skative.net.PoolQueryResult
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.Events
import dev.forgesworn.skative.protocol.Filter
import dev.forgesworn.skative.protocol.NostrEvent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * What a profile edit merges onto. [event] is the newest kind 0 known for the
 * rider -- from any relay that answered, or from [OwnProfileCache] -- and
 * [complete] is whether an edit may be merged onto it now:
 *
 * - with a base, as soon as one relay has finished answering. A relay that is
 *   slow or dead (relay.damus.io on 2026-10-01) must not hold every edit.
 * - with no base at all, only when every configured relay sent EOSE with
 *   nothing. A relay that is slow, or that cannot be reached, may be the only
 *   one holding the profile, and `{}` would wipe it; the edit waits, and
 *   [waitingOn] names those relays so the rider can see why (and remove a
 *   dead one).
 *
 * A kind 0 dated more than [OwnProfileCache.MAX_FUTURE_SECONDS] ahead of the
 * phone's clock is never a base. If one is all there is, [clockBehind] says
 * the edit is waiting for the phone's clock.
 */
internal data class PublicProfileLookup(
    val event: NostrEvent?,
    val complete: Boolean,
    val waitingOn: List<String> = emptyList(),
    val clockBehind: Boolean = false,
)

internal suspend fun lookupPublicProfile(
    pool: RelayPool,
    pubkey: String,
    cache: OwnProfileCache? = null,
    now: Long = System.currentTimeMillis() / 1000,
): PublicProfileLookup {
    if (!pool.awaitReady(5_000)) return PublicProfileLookup(cache?.newest(pubkey, now), false, pool.relays.value)
    val result = pool.queryResult(listOf(Filter(authors = listOf(pubkey), kinds = listOf(0), limit = 1)), 5_000)
    return profileLookup(result, pubkey, cache, now)
}

internal fun profileLookup(
    result: PoolQueryResult,
    pubkey: String,
    cache: OwnProfileCache? = null,
    now: Long = System.currentTimeMillis() / 1000,
): PublicProfileLookup {
    val own = result.events.filter { it.kind == 0 && it.pubkey == pubkey && Events.verify(it) }
    val (future, current) = own.partition { OwnProfileCache.inFuture(it, now) }
    val fromRelays = current.minWithOrNull(compareByDescending<NostrEvent> { it.createdAt }.thenBy { it.id })
    if (fromRelays != null && runCatching { Json.parseToJsonElement(fromRelays.content) is JsonObject }.getOrDefault(false).not())
        return PublicProfileLookup(null, false, result.unanswered)
    fromRelays?.let { cache?.offer(it, now) }
    val cached = cache?.newest(pubkey, now)
    val base = listOfNotNull(fromRelays, cached).reduceOrNull { a, b -> if (OwnProfileCache.newerThan(b, a)) b else a }
    if (base == null && future.isNotEmpty()) return PublicProfileLookup(null, false, clockBehind = true)
    val complete = if (base != null) result.answered else result.complete
    return PublicProfileLookup(base, complete, if (complete) emptyList() else result.unanswered)
}
