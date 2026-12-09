package dev.forgesworn.skative.identity

import dev.forgesworn.skative.net.RelayHealth
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.Filter
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.social.Friend
import dev.forgesworn.skative.social.meaningfulName
import dev.forgesworn.skative.social.PublicFeedMapping
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

data class PublicFriendName(val name: String?, val nip05: String?)

/**
 * Display enrichment, separate from Signet's private labels and sharing permissions.
 * Only keys in the current authorised directory are queried, on configured relays.
 * There is one collector per repository, cancelled when its owner, keys or relay set changes.
 * Signed public events persist in a dedicated cache; labels and directory data never enter it.
 */
class PublicFriendProfiles internal constructor(
    private val cache: OwnProfileCache,
    private val scope: CoroutineScope,
    private val availableRelays: Flow<Set<String>>,
    private val query: suspend (List<String>) -> List<NostrEvent>,
    private val now: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    constructor(pool: RelayPool, cache: OwnProfileCache, scope: CoroutineScope) : this(
        cache, scope,
        pool.health.map { health -> health.filterValues { it == RelayHealth.CONNECTED }.keys },
        { keys ->
            pool.queryResult(keys.map { Filter(authors = listOf(it), kinds = listOf(0), limit = 1) }, 5_000).events
        },
    )

    private val _names = MutableStateFlow<Map<String, PublicFriendName>>(emptyMap())
    val names: StateFlow<Map<String, PublicFriendName>> = _names.asStateFlow()
    private var started = false

    internal fun start(directory: Flow<Pair<String?, List<Friend>>>) {
        check(!started)
        started = true
        scope.launch {
            // Cooldowns are scoped to a login, with no background polling or live subscriptions.
            var lastOwner: String? = null
            val nextAttempt = mutableMapOf<String, Long>()
            val keys = directory.distinctUntilChanged().map { (owner, friends) ->
                Triple(owner, friends.map { it.pubkey.lowercase() }.toSet(),
                    friends.filter { meaningfulName(it.signetName, it.pubkey) == null }
                        .map { it.pubkey.lowercase() }.toSet())
            }
            combine(keys, availableRelays.distinctUntilChanged()) { directoryKeys, relays -> directoryKeys to relays }
                .collectLatest { (directoryKeys, relays) ->
                    val (owner, allowed, missing) = directoryKeys
                    if (owner != lastOwner) { nextAttempt.clear(); lastOwner = owner }
                    nextAttempt.keys.retainAll(allowed)
                    fun showCache() { _names.value = cachedNames(allowed) }
                    showCache()
                    if (owner == null || relays.isEmpty()) return@collectLatest
                    val due = missing.filter { (nextAttempt[it] ?: 0) <= now() }.sorted()
                    for (batch in due.chunked(BATCH_SIZE)) {
                        val events = try { query(batch) }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { emptyList() }
                        currentCoroutineContext().ensureActive()
                        // OwnProfileCache enforces signature, kind, JSON object, future bounds,
                        // and replaceable-event ordering. A relay cannot smuggle another key in.
                        events.filter { it.pubkey.lowercase() in batch }.forEach { cache.offer(it, now()) }
                        batch.forEach { key ->
                            nextAttempt[key] = now() + if (cachedNames(setOf(key)).isEmpty()) RETRY_SECONDS else REFRESH_SECONDS
                        }
                        showCache()
                    }
                }
        }
    }

    internal fun cachedNames(pubkeys: Set<String>): Map<String, PublicFriendName> = pubkeys.mapNotNull { key ->
        val event = cache.newest(key, now()) ?: return@mapNotNull null
        publicFriendName(event)?.let { key to it }
    }.toMap()

    companion object {
        internal const val BATCH_SIZE = 50
        internal const val RETRY_SECONDS = 15 * 60L
        internal const val REFRESH_SECONDS = 24 * 60 * 60L
    }
}

/** Public fields are untrusted text, even when their event is authentically signed. */
internal fun publicFriendName(event: NostrEvent): PublicFriendName? {
    val obj = runCatching { Json.parseToJsonElement(event.content) as? JsonObject }.getOrNull() ?: return null
    fun field(key: String): String? = (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        ?.let { PublicFeedMapping.clean(it).take(64) }?.let { meaningfulName(it, event.pubkey) }
    val name = field("display_name") ?: field("name")
    val nip05 = field("nip05")
    return if (name == null && nip05 == null) null else PublicFriendName(name, nip05)
}
