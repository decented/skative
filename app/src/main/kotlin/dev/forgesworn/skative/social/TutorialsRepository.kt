package dev.forgesworn.skative.social

import androidx.room.withTransaction
import dev.forgesworn.skative.core.CleanResult
import dev.forgesworn.skative.core.LinkKind
import dev.forgesworn.skative.core.SavedTutorial
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.TutorialOrder
import dev.forgesworn.skative.core.YouTubeLinks
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.data.db.TutorialLinkEntity
import dev.forgesworn.skative.data.db.TutorialLinkTombstoneEntity
import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.protocol.TutorialLink
import dev.forgesworn.skative.protocol.UnsignedEvent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import java.util.UUID

/** What came of [TutorialsRepository.save]. */
sealed interface SaveTutorialResult {
    data class Saved(val id: String) : SaveTutorialResult

    /** This link is already saved for exactly this variant. */
    data class AlreadySaved(val id: String) : SaveTutorialResult
}

/** The one rumor kind a friend's saved link arrives as (§32), as [FeedSync] hands it over. */
interface TutorialInbox {
    /** A share or a withdrawal, kind 30593, from [sender], opened by [me]. */
    suspend fun onTutorialLink(rumor: UnsignedEvent, sender: String, me: String)
}

/**
 * YouTube links saved against a trick variant, the rider's own and the ones
 * friends shared (§32, §35 session 11).
 *
 * Nothing here decides what is a YouTube link (that is [YouTubeLinks]) or who
 * is a friend (that is [FriendsRepository.friend]: Kin and Kith). Everything
 * the rider sees is filtered to the logged-in rider, and what a friend shared
 * is shown only while they are still a friend.
 */
class TutorialsRepository(
    private val db: SkativeDatabase,
    private val friends: FriendsRepository,
    private val signers: SignerProvider,
    private val publisher: Publisher,
    private val now: () -> Long = System::currentTimeMillis,
    /** Wake the outbox after queueing something; the poll would get there in seconds anyway. */
    private val kick: () -> Unit = {},
) : TutorialInbox {

    private val dao get() = db.tutorialLinkDao()

    // ---- reading -------------------------------------------------------------

    /**
     * Every link saved or received for one trick, in any of its variants,
     * unordered ([TutorialOrder] orders them). A received row is only listed
     * while its sender is still a friend.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeForTrick(sport: Sport, trickId: String): Flow<List<SavedTutorial>> =
        signers.activePubkey.flatMapLatest { pubkey ->
            if (pubkey == null) {
                flowOf(emptyList())
            } else {
                val me = pubkey.lowercase()
                combine(dao.observeForTrick(me, sport.id, trickId), friendKeys()) { rows, current ->
                    rows.filter { it.fromPubkey.isEmpty() || it.fromPubkey in current }.map { it.toSaved() }
                }
            }
        }

    /**
     * Every saved link of [sport], by trick, unordered: the rider's own and
     * those of friends who are still friends. The "Tutorial" chip orders them
     * beside the uploads ([dev.forgesworn.skative.ui.trick.TutorialUploads.chips]).
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeSavedBySport(sport: Sport): Flow<Map<String, List<SavedTutorial>>> =
        signers.activePubkey.flatMapLatest { pubkey ->
            if (pubkey == null) {
                flowOf(emptyMap())
            } else {
                val me = pubkey.lowercase()
                combine(dao.observeForSport(me, sport.id), friendKeys()) { rows, current ->
                    rows.filter { it.fromPubkey.isEmpty() || it.fromPubkey in current }
                        .groupBy({ it.trickId }, { it.toSaved() })
                }
            }
        }

    private fun friendKeys(): Flow<Set<String>> =
        friends.observeFriends().map { list -> list.mapTo(mutableSetOf()) { it.pubkey.lowercase() } }

    // ---- the rider's own saves -----------------------------------------------

    /**
     * Saves [link] against a variant. With [share] on, the rider's Kin and
     * Kith are sent it. A link already saved for exactly this variant is not
     * saved twice.
     */
    suspend fun save(
        link: CleanResult.Ok,
        title: String,
        sport: Sport,
        trickId: String,
        contextId: String,
        modifierIds: List<String>,
        share: Boolean,
    ): SaveTutorialResult {
        require(trickId.isNotBlank()) { "a tutorial is saved against a trick" }
        val me = signers.requirePubkey().lowercase()
        val modifiers = modifierIds.joined()

        val queued = db.withTransaction {
            dao.ownFor(me, link.url, sport.id, trickId, contextId, modifiers)?.let {
                return@withTransaction SaveTutorialResult.AlreadySaved(it.id)
            }
            val id = UUID.randomUUID().toString()
            val at = now() / 1000
            dao.upsert(
                TutorialLinkEntity(
                    id = id,
                    ownerPubkey = me,
                    fromPubkey = "",
                    url = link.url,
                    kind = link.kind.name,
                    title = TutorialLink.tidyTitle(title),
                    sport = sport.id,
                    trickId = trickId,
                    contextId = contextId,
                    modifierIds = modifiers,
                    shared = share,
                    createdAt = at,
                    updatedAt = at,
                ),
            )
            if (share) publisher.publishTutorialLink(id, withdraw = false, expectedOwner = me)
            SaveTutorialResult.Saved(id)
        }
        if (queued is SaveTutorialResult.Saved && share) kick()
        return queued
    }

    /**
     * Changes a saved link's title and whether it is shared. Sharing it (again)
     * sends the friends the new version; unsharing it withdraws it. Returns
     * false when it is not one of the logged-in rider's own saves.
     */
    suspend fun edit(id: String, title: String, shared: Boolean): Boolean {
        val me = signers.requirePubkey().lowercase()
        var queued = false
        val found = db.withTransaction {
            val row = dao.byKey(me, "", id) ?: return@withTransaction false
            val newTitle = TutorialLink.tidyTitle(title)
            if (newTitle == row.title && shared == row.shared) return@withTransaction true
            // Strictly later than what the friends hold, even inside one second, so the update is news.
            // An unshare carries the same time, so it is later than the share it withdraws.
            val at = maxOf(now() / 1000, row.updatedAt + 1)
            dao.upsert(row.copy(title = newTitle, shared = shared, updatedAt = at))
            when {
                shared -> publisher.publishTutorialLink(id, withdraw = false, expectedOwner = me)
                row.shared -> publisher.publishTutorialLink(id, withdraw = true, at = at, expectedOwner = me)
                else -> null
            }?.let { queued = true }
            true
        }
        if (queued) kick()
        return found
    }

    /** Takes one of the rider's own saves away; a shared one is withdrawn from the friends who have it. */
    suspend fun delete(id: String): Boolean {
        val me = signers.requirePubkey().lowercase()
        var queued = false
        val found = db.withTransaction {
            val row = dao.byKey(me, "", id) ?: return@withTransaction false
            dao.delete(me, "", id)
            if (row.shared) {
                // The row is gone by the time the job runs, so the time goes in the job: strictly later than the share.
                publisher.publishTutorialLink(id, withdraw = true, at = maxOf(now() / 1000, row.updatedAt + 1), expectedOwner = me)
                queued = true
            }
            true
        }
        if (queued) kick()
        return found
    }

    // ---- receiving -----------------------------------------------------------

    override suspend fun onTutorialLink(rumor: UnsignedEvent, sender: String, me: String) {
        ingest(rumor, sender, me)
    }

    /**
     * Stores, updates or deletes a friend's copy. Returns whether the rider's
     * list changed.
     *
     * A share is dropped when: the sender is the rider or not a Kin or Kith
     * friend; the sport is unknown; the URL is not one [YouTubeLinks] accepts
     * (it is cleaned again here, and the cleaned form is what is stored, so
     * nothing a sender wrote is ever opened as it came); it is not newer than
     * the copy held, or than a withdrawal of it; or the sender already has
     * [MAX_RECEIVED_PER_FRIEND] rows here.
     *
     * A withdrawal deletes the sender's row with that `d`, and only that, but
     * only if it is newer than the copy held. It leaves a tombstone, so a
     * share older than it that turns up later (wraps are backdated, and arrive
     * in any order) stays out; a newer share brings the link back. Both
     * decisions go by the rumor's time, so the sender makes a withdrawal and a
     * re-share strictly later than what they replace.
     */
    suspend fun ingest(rumor: UnsignedEvent, sender: String, me: String): Boolean {
        val link = TutorialLink.parse(rumor) ?: return false
        val owner = me.lowercase()
        val from = sender.lowercase()
        if (from == owner || friends.friend(from) == null) return false

        val nowSeconds = now() / 1000
        // Not far past now: a far-future time would outrank every real update for good. A little past it
        // is allowed, because a sender's clock may run ahead and its edits are each a second after the last.
        val at = minOf(rumor.createdAt, nowSeconds + MAX_CLOCK_SKEW_SECONDS)

        if (link.deleted) return db.withTransaction { withdraw(owner, from, link.id, at, nowSeconds) }

        val clean = YouTubeLinks.clean(link.url) as? CleanResult.Ok ?: return false
        val sport = Sport.fromIdOrNull(link.sport) ?: return false

        return db.withTransaction {
            val tombstone = dao.tombstone(owner, from, link.id)
            if (tombstone != null && at <= tombstone.withdrawnAt) return@withTransaction false
            val held = dao.byKey(owner, from, link.id)
            if (held != null && at <= held.updatedAt) return@withTransaction false
            if (held == null && dao.countFrom(owner, from) >= MAX_RECEIVED_PER_FRIEND) return@withTransaction false
            dao.upsert(
                TutorialLinkEntity(
                    id = link.id,
                    ownerPubkey = owner,
                    fromPubkey = from,
                    url = clean.url,
                    kind = clean.kind.name,
                    title = link.title,
                    sport = sport.id,
                    trickId = link.trick,
                    contextId = link.context.orEmpty(),
                    modifierIds = link.modifiers.joined(),
                    shared = false,
                    createdAt = held?.createdAt ?: at,
                    updatedAt = at,
                ),
            )
            // Newer than the withdrawal: the link is back, and the tombstone has done its work.
            if (tombstone != null) dao.deleteTombstone(owner, from, link.id)
            true
        }
    }

    /** True when a row the rider could see was removed. Runs inside a transaction. */
    private suspend fun withdraw(owner: String, from: String, id: String, at: Long, nowSeconds: Long): Boolean {
        val held = dao.byKey(owner, from, id)
        if (held != null && at <= held.updatedAt) return false
        val tombstone = dao.tombstone(owner, from, id)
        if (tombstone != null && at <= tombstone.withdrawnAt) return false
        if (held != null) dao.delete(owner, from, id)
        dao.putTombstone(TutorialLinkTombstoneEntity(id = id, ownerPubkey = owner, fromPubkey = from, withdrawnAt = at, recordedAt = nowSeconds))
        // Bounded: old ones go, and no sender keeps more than the cap, the most recently recorded winning.
        dao.pruneTombstones(owner, nowSeconds - TOMBSTONE_KEEP_SECONDS)
        dao.trimTombstones(owner, from, MAX_TOMBSTONES_PER_FRIEND)
        return held != null
    }

    // ---- mapping -------------------------------------------------------------

    private fun List<String>.joined(): String = distinct().sorted().joinToString(",")

    private fun TutorialLinkEntity.toSaved() = SavedTutorial(
        id = id,
        url = url,
        kind = LinkKind.fromStored(kind),
        title = title,
        contextId = contextId,
        modifierIds = modifierIds.split(',').filter { it.isNotBlank() },
        fromPubkey = fromPubkey.takeIf { it.isNotEmpty() },
        savedAt = updatedAt,
        shared = shared,
    )

    companion object {
        /** The most rows one friend may hold here: a Kin or Kith is not a way to fill the table. */
        const val MAX_RECEIVED_PER_FRIEND: Int = 100

        /** The most withdrawals one friend may have remembered here: the same flood, in smaller rows. */
        const val MAX_TOMBSTONES_PER_FRIEND: Int = 200

        /** How long a withdrawal is remembered: wraps are not backdated by more than days, relays hold them for weeks. */
        const val TOMBSTONE_KEEP_SECONDS: Long = 30L * 86_400

        /** How far past this phone's clock a rumor's time may be and still count as it says. */
        const val MAX_CLOCK_SKEW_SECONDS: Long = 86_400
    }
}
