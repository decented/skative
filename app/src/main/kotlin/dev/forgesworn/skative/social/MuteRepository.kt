package dev.forgesworn.skative.social

import dev.forgesworn.skative.contacts.ContactsDirectory
import dev.forgesworn.skative.data.FeedPreferences
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.Filter
import dev.forgesworn.skative.protocol.Nip51MuteList
import dev.forgesworn.skative.protocol.NostrEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine

/**
 * The rider's own moderation of the open feed (§14).
 *
 * NIP-51 kind 10000 is **replaceable**, which is the whole difficulty: a mute
 * is not an increment, it is the entire list published again. So every write
 * here reads the list off the relays first and edits that -- publishing a list
 * built from nothing would silently unmute everybody the rider had ever muted,
 * including from other clients.
 *
 * Two consequences follow, and both are deliberate:
 *
 * - **The local mirror is applied immediately, the publish is queued.** A
 *   rider who mutes somebody should never see them again in that scroll, signal
 *   or no signal. [FeedPreferences.mutedPubkeys] is what the feed filters on;
 *   the relay catches up through the outbox.
 * - **A mute is private by default.** A public mute list is a public
 *   accusation, and somebody blocking a person who bullies them should not have
 *   to announce it. [Nip51MuteList] encrypts the entry to the author's own key.
 */
class MuteRepository(
    private val db: SkativeDatabase,
    private val signers: SignerProvider,
    private val pool: RelayPool,
    private val preferences: FeedPreferences,
    private val publisher: Publisher,
    private val contacts: ContactsDirectory? = null,
) {

    /** Who this device is hiding, right now. */
    fun observeMuted(): Flow<Set<String>> = contacts?.let { directory ->
        combine(preferences.mutedPubkeys, directory.state, signers.activePubkey) { local, _, _ ->
            local + directory.current().contacts.blockedPubkeys
        }
    } ?: preferences.mutedPubkeys

    private suspend fun localMuted(): Set<String> = preferences.mutedPubkeys.first()

    suspend fun muted(): Set<String> = localMuted() + contacts?.current()?.contacts?.blockedPubkeys.orEmpty()

    fun publicFeedAllowed(): Boolean = contacts?.current()?.blocksAvailable != false

    suspend fun isMuted(pubkey: String): Boolean = !publicFeedAllowed() || pubkey.lowercase() in muted()

    /**
     * Hides an author here and now, drops what they have already sent, and
     * queues the NIP-51 replacement.
     *
     * The rows go rather than being filtered at read time so that "muted"
     * survives a process death without the feed having to remember why forty
     * cards are missing.
     */
    suspend fun mute(pubkey: String) {
        // Before the local mute, not after: the list goes out as the rider.
        signers.requirePubkey()
        val key = pubkey.lowercase()
        preferences.setMutedPubkeys(localMuted() + key)
        db.publicFeedDao().deleteByAuthor(key)
        publisher.publishMute(key, muted = true)
    }

    /** The other direction, for a rider who changes their mind. */
    suspend fun unmute(pubkey: String) {
        signers.requirePubkey()
        val key = pubkey.lowercase()
        preferences.setMutedPubkeys(localMuted() - key)
        publisher.publishMute(key, muted = false)
    }

    /**
     * Reads the rider's own kind 10000 off the relays and mirrors it locally.
     *
     * The relays' copy wins over the mirror -- but only once this device has
     * nothing left to say. A mute is applied locally and *queued*, so between
     * the tap and the flush the relay's copy is a list that predates the
     * rider's decision, and a refresh landing in that window used to hand them
     * back the person they had just blocked. [MuteMerge] is the rule; the
     * queue is what tells it whether to trust the relay yet.
     *
     * Nothing is published: this is a read.
     */
    suspend fun refreshOnce() {
        val me = signers.requirePubkey().lowercase()
        val read = readNewest() ?: return
        // Never back in time (review 0.5.2, M10): a relay that missed the
        // latest list hands back an older one, and mirroring it would undo
        // mutes the rider has already made. Per identity, for this process.
        val seen = newestApplied[me]
        if (seen != null && read.second < seen) return
        newestApplied[me] = read.second
        val list = read.first
        val relay = (list.publicPubkeys + list.privatePubkeys).toSet()
        preferences.setMutedPubkeys(MuteMerge.merge(relay, localMuted(), pendingMutes()))
    }

    /** The `created_at` of the newest list each identity has mirrored here. */
    private val newestApplied = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** The mute writes this device has queued and not yet flushed, oldest first. */
    private suspend fun pendingMutes(): List<MuteMerge.Pending> =
        runCatching { db.outboxDao().pendingMutePayloads() }
            .getOrDefault(emptyList())
            .mapNotNull { MuteMerge.parsePending(it) }

    /**
     * The rider's current mute list as the relays hold it, decrypted.
     *
     * Returns null when no relay answered at all, which is a different fact
     * from "the list is empty" and must not be published as one -- see
     * [Publisher.publishMuteList], which refuses to write over a list it could
     * not read.
     */
    suspend fun readList(): Nip51MuteList? = readNewest()?.first

    /**
     * The newest list and its `created_at`, or null unless every relay
     * finished answering (review 0.5.2, M10). A connected socket is not an
     * answer, and one relay that answered with an older copy while the one
     * holding the newest was still connecting would roll the mirror back.
     */
    private suspend fun readNewest(): Pair<Nip51MuteList, Long>? {
        val me = signers.requirePubkey()
        val answer = runCatching {
            pool.queryResult(listOf(Filter(kinds = listOf(Nip51MuteList.KIND), authors = listOf(me), limit = 5)))
        }.getOrNull() ?: return null
        if (!answer.complete) return null
        val newest = newest(answer.events, me) ?: return null
        val list = Nip51MuteList.parse(newest, signers.requireSigner(), expectedAuthor = me) ?: return null
        return list to newest.createdAt
    }

    companion object {
        /**
         * Kind 10000 is replaceable: newest `created_at` wins, ties broken by
         * id -- and only the rider's own events are candidates at all.
         *
         * An `authors` filter is a request, not a guarantee. A relay free to
         * answer it with somebody else's kind 10000 could put a list of its own
         * choosing in front of this device, and the very next mute would
         * *republish* it under the rider's key: everyone they had blocked,
         * silently unblocked, in a list they signed. So the author is checked
         * here, where the choice is made, rather than trusted from the filter.
         */
        fun newest(events: List<NostrEvent>, author: String): NostrEvent? =
            events.filter { it.kind == Nip51MuteList.KIND && it.pubkey.equals(author, ignoreCase = true) }
                .minWithOrNull(compareByDescending<NostrEvent> { it.createdAt }.thenBy { it.id })
    }
}


/**
 * How a relay's mute list and this device's own meet (§14).
 *
 * Kind 10000 is replaceable, so a refresh is a whole-list overwrite, and it
 * runs on a schedule the rider knows nothing about. Two facts have to be kept
 * apart:
 *
 * - **The relay's copy is authoritative once this device is quiet.** That is
 *   the point of refreshing: a mute the rider made in another client arrives,
 *   and an *unmute* they made there takes effect too.
 * - **It is stale while anything is queued.** A rider who mutes somebody with
 *   no signal has a PUBLISH_MUTE waiting and a relay copy from before it. So
 *   while any mute write is in flight the mirror does not shrink at all: the
 *   relay's list is added to, never subtracted from, except by the rider's own
 *   queued unmutes.
 *
 * Pure, because "did that block survive a background refresh" is the kind of
 * thing that should be answerable without a relay.
 */
object MuteMerge {

    /** One queued PUBLISH_MUTE: who, and which way. */
    data class Pending(val pubkey: String, val muted: Boolean)

    fun merge(relay: Set<String>, local: Set<String>, pending: List<Pending>): Set<String> {
        val normalisedRelay = relay.map { it.lowercase() }.toSet()
        if (pending.isEmpty()) return normalisedRelay
        // Oldest first, so two answers about one person resolve to the last.
        val intent = pending.associate { it.pubkey.lowercase() to it.muted }
        val base = normalisedRelay + local.map { it.lowercase() }
        return (base + intent.filterValues { it }.keys) - intent.filterValues { !it }.keys
    }

    /** [Publisher.publishMute]'s payload, back again. Null for anything unreadable. */
    fun parsePending(payload: String): Pending? = try {
        val obj = kotlinx.serialization.json.Json.parseToJsonElement(payload)
            as? kotlinx.serialization.json.JsonObject
        val pubkey = obj?.get("pubkey")?.let {
            (it as? kotlinx.serialization.json.JsonPrimitive)?.content
        }?.takeIf { it.isNotBlank() }
        val muted = obj?.get("muted")?.let {
            (it as? kotlinx.serialization.json.JsonPrimitive)?.content?.toBooleanStrictOrNull()
        }
        if (pubkey == null || muted == null) null else Pending(pubkey.lowercase(), muted)
    } catch (_: Exception) {
        null
    }
}
