package dev.forgesworn.skative.social

import android.net.Uri
import androidx.room.withTransaction
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.UploadedTutorial
import dev.forgesworn.skative.data.RemoteClipCache
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.data.db.TutorialMarkEntity
import dev.forgesworn.skative.data.db.TutorialVideoEntity
import dev.forgesworn.skative.data.db.TutorialVideoTombstoneEntity
import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.media.MediaGeometry
import dev.forgesworn.skative.protocol.ClipCrypto
import dev.forgesworn.skative.protocol.Digests
import dev.forgesworn.skative.protocol.TutorialLink
import dev.forgesworn.skative.protocol.TutorialVideo
import dev.forgesworn.skative.protocol.TutorialWorked
import dev.forgesworn.skative.protocol.UnsignedEvent
import dev.forgesworn.skative.protocol.toHex
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import java.io.File
import java.io.IOException
import java.util.UUID

/** What came of [TutorialVideosRepository.saveUpload]. */
sealed interface SaveUploadResult {
    data class Saved(val id: String) : SaveUploadResult

    /** The cut is over [TutorialVideo.MAX_SECONDS]: nothing was transcoded. */
    data object TooLong : SaveUploadResult

    /** The transcoded file is over [TutorialVideosRepository.MAX_UPLOAD_BYTES]: it was deleted. */
    data object TooBig : SaveUploadResult

    /** The cut or the transcode failed, or the tutorial's details were not fit to send. The file is gone. */
    data class Failed(val message: String?) : SaveUploadResult
}

/**
 * One uploaded tutorial as the screens use it (§29a): [tutorial] is the pure
 * core row the trick page orders, and the rest is what the filter, the player
 * and the sheets need beside it.
 */
data class UploadedTutorialItem(
    /** The wire `d`: with [authorPubkey] it names the row. */
    val id: String,
    val tutorial: UploadedTutorial,
    /** Who made it: the rider's own pubkey for an upload of theirs. */
    val authorPubkey: String,
    /** The author's own "Not for under-18s". */
    val notForU18: Boolean,
    /** Own uploads only: the video on this phone. */
    val filePath: String?,
    val width: Int?,
    val height: Int?,
    /** Received rows only: when the rider said it worked for them (seconds), or null. */
    val workedAt: Long?,
    /** The blob the row names now, or null; a fetched copy is played only while it is a copy of this one. */
    val blobHash: String? = null,
) {
    /** `30596:<author>:<d>`, the key every report, filter and mark uses. */
    val address: String get() = tutorial.address
    val isOwn: Boolean get() = tutorial.fromPubkey == null
}

/** A friend's tutorial downloaded to this phone: the playable [path], a copy of blob [blobHash]. */
data class FetchedTutorial(val path: String, val blobHash: String)

/** A friend who said a tutorial of the rider's worked for them. */
data class TutorialMark(val fromPubkey: String, val at: Long)

/** The two rumor kinds a friend's uploaded tutorial arrives as (§29a, §29b), as [FeedSync] hands them over. */
interface TutorialVideoInbox {
    /** A share or a withdrawal, kind 30596, from [sender], opened by [me]. */
    suspend fun onTutorialVideo(rumor: UnsignedEvent, sender: String, me: String)

    /**
     * A "worked for me" mark or its withdrawal, kind 30597. Returns whether
     * it was taken: false is a mark to be dropped (and the wrap forgotten).
     */
    suspend fun onTutorialWorked(rumor: UnsignedEvent, sender: String, me: String): Boolean
}

/**
 * Tutorial videos the rider uploaded against a trick variant and the ones
 * friends shared (§29a, §29b, §35 session 14).
 *
 * The rider's own are cut into `tutorials/` here and sent to their Kin by
 * the outbox ([Publisher.publishTutorialVideo]); a friend's are rows
 * only, and the video is fetched, decrypted and kept in the cache on a tap.
 * Nothing here decides who is a friend (that is [FriendsRepository.friend]:
 * Kin and Kith) or what a "worked for me" is worth. Everything the rider sees
 * is the logged-in rider's, and what a friend shared is shown only while they
 * are still a friend.
 */
class TutorialVideosRepository(
    private val db: SkativeDatabase,
    private val friends: FriendsRepository,
    private val signers: SignerProvider,
    private val publisher: Publisher,
    /** Where the rider's own videos live: `filesDir/tutorials`. */
    private val tutorialsDir: File,
    /** Where a friend's is kept once fetched. */
    private val cache: RemoteClipCache,
    private val now: () -> Long = System::currentTimeMillis,
    /** Wake the outbox after queueing something; the poll would get there in seconds anyway. */
    private val kick: () -> Unit = {},
    /** The jobs queued for one row, as [OutboxStore.observeForClaim] gives them. */
    private val jobsFor: (rowId: String) -> Flow<List<OutboxJob>> = { flowOf(emptyList()) },
    /**
     * What actually cuts and transcodes the video: `ClipTrimmer.trim` in the
     * app, with the short-side cap handed in as the last argument.
     *
     * A seam for the reason [dev.forgesworn.skative.data.TrainSaver]'s is:
     * Transformer needs a real device to export anything, so a test
     * substitutes a function that writes a file and watches what it was asked.
     */
    private val trim: suspend (
        sourceUri: Uri,
        startMs: Long,
        endMs: Long,
        output: File,
        sourceWidth: Int,
        sourceHeight: Int,
        rotationDegrees: Int,
        maxShortSide: Int,
        onProgress: (Float) -> Unit,
    ) -> File,
) : TutorialVideoInbox {

    private val dao get() = db.tutorialVideoDao()

    // ---- reading -------------------------------------------------------------

    /**
     * Every tutorial uploaded or received for one trick, in any of its
     * variants, unordered ([dev.forgesworn.skative.core.TutorialOrder] orders
     * them). A received row is only listed while its sender is still a friend.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeForTrick(sport: Sport, trickId: String): Flow<List<UploadedTutorialItem>> =
        signers.activePubkey.flatMapLatest { pubkey ->
            if (pubkey == null) {
                flowOf(emptyList())
            } else {
                val me = pubkey.lowercase()
                combine(dao.observeForTrick(me, sport.id, trickId), friendKeys()) { rows, current ->
                    rows.filter { it.fromPubkey.isEmpty() || it.fromPubkey in current }.map { it.toItem(me) }
                }
            }
        }

    /** [observeForTrick] for every trick of [sport], for the "Tutorial" chip on a suggestion. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeForSport(sport: Sport): Flow<List<UploadedTutorialItem>> =
        signers.activePubkey.flatMapLatest { pubkey ->
            if (pubkey == null) {
                flowOf(emptyList())
            } else {
                val me = pubkey.lowercase()
                combine(dao.observeForSport(me, sport.id), friendKeys()) { rows, current ->
                    rows.filter { it.fromPubkey.isEmpty() || it.fromPubkey in current }.map { it.toItem(me) }
                }
            }
        }

    /** The rider's own upload [id], for its player and sheet; null once it is deleted. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeOwn(id: String): Flow<UploadedTutorialItem?> =
        signers.activePubkey.flatMapLatest { pubkey ->
            if (pubkey == null) {
                flowOf(null)
            } else {
                val me = pubkey.lowercase()
                dao.observeByKey(me, "", id).map { it?.toItem(me) }
            }
        }

    /** A friend's tutorial [id], for its player; null once withdrawn or once [from] is no longer a friend. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeReceived(from: String, id: String): Flow<UploadedTutorialItem?> =
        signers.activePubkey.flatMapLatest { pubkey ->
            if (pubkey == null) {
                flowOf(null)
            } else {
                val me = pubkey.lowercase()
                val sender = from.lowercase()
                combine(dao.observeByKey(me, sender, id), friendKeys()) { row, current ->
                    row?.takeIf { sender in current }?.toItem(me)
                }
            }
        }

    /** The friends who said the rider's own tutorial [id] worked for them, oldest first, while they are still friends. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeMarks(id: String): Flow<List<TutorialMark>> =
        signers.activePubkey.flatMapLatest { pubkey ->
            if (pubkey == null) {
                flowOf(emptyList())
            } else {
                val me = pubkey.lowercase()
                combine(dao.observeMarks(me, id), friendKeys()) { marks, current ->
                    marks.filter { it.fromPubkey in current }.map { TutorialMark(it.fromPubkey, it.at) }
                }
            }
        }

    /**
     * The jobs queued for the rider's own upload [id]: while one runs its
     * `progress` is the upload, and a Blossom refusal or a relay failure is the
     * job's `lastError` ("Retrying after" while it has attempts left, FAILED
     * with a Retry once it has none). The same source as a clip's.
     */
    fun observeJobs(id: String): Flow<List<OutboxJob>> = jobsFor(id)

    private fun friendKeys(): Flow<Set<String>> =
        friends.observeFriends().map { list -> list.mapTo(mutableSetOf()) { it.pubkey.lowercase() } }

    // ---- the rider's own uploads ---------------------------------------------

    /**
     * Cuts [startMs]..[endMs] out of [sourceUri] into `tutorials/` at a short
     * side of [MAX_SHORT_SIDE], and saves it against a variant. With [shared]
     * on, the rider's Kin are sent it.
     *
     * Refused over [TutorialVideo.MAX_SECONDS] before any work is done, and
     * over [MAX_UPLOAD_BYTES] once transcoded (the file is deleted). A failed
     * cut leaves no file and no row.
     */
    suspend fun saveUpload(
        sourceUri: Uri,
        startMs: Long,
        endMs: Long,
        rotationDegrees: Int,
        sourceWidth: Int,
        sourceHeight: Int,
        sport: Sport,
        trickId: String,
        contextId: String?,
        modifierIds: List<String>,
        title: String,
        shared: Boolean,
        notForU18: Boolean,
        onProgress: (Float) -> Unit = {},
    ): SaveUploadResult {
        val me = signers.requirePubkey().lowercase()
        val length = endMs - startMs
        if (length <= 0) return SaveUploadResult.Failed("a tutorial needs a positive length")
        if (length > TutorialVideo.MAX_SECONDS * 1000L) return SaveUploadResult.TooLong
        val tidy = TutorialLink.tidyTitle(title)
        val modifiers = modifierIds.joined()
        val id = UUID.randomUUID().toString()
        if (tidy.isEmpty()) return SaveUploadResult.Failed("a tutorial needs a title")
        if (!fits(id, sport.id, trickId, contextId, modifierIds)) return SaveUploadResult.Failed("that tutorial's details are not fit to send")

        tutorialsDir.mkdirs()
        val file = File(tutorialsDir, "$id.mp4")
        try {
            trim(sourceUri, startMs, endMs, file, sourceWidth, sourceHeight, rotationDegrees, MAX_SHORT_SIDE, onProgress)
        } catch (cancelled: CancellationException) {
            file.delete()
            throw cancelled
        } catch (failure: Exception) {
            file.delete()
            return SaveUploadResult.Failed(failure.message)
        }
        if (file.length() > MAX_UPLOAD_BYTES) {
            file.delete()
            return SaveUploadResult.TooBig
        }

        val size = MediaGeometry.exportPlan(sourceWidth, sourceHeight, rotationDegrees, MAX_SHORT_SIDE).outputSize
        val at = now() / 1000
        try {
            db.withTransaction {
                dao.upsert(
                    TutorialVideoEntity(
                        id = id,
                        ownerPubkey = me,
                        fromPubkey = "",
                        title = tidy,
                        sport = sport.id,
                        trickId = trickId,
                        contextId = contextId?.takeIf { it.isNotBlank() },
                        modifierIds = modifiers,
                        filePath = file.absolutePath,
                        durationMs = length,
                        width = size?.first,
                        height = size?.second,
                        shared = shared,
                        notForU18 = notForU18,
                        createdAt = at,
                        updatedAt = at,
                    ),
                )
                if (shared) publisher.publishTutorialVideo(id, withdraw = false, expectedOwner = me)
            }
        } catch (failure: Exception) {
            file.delete()
            throw failure
        }
        if (shared) kick()
        return SaveUploadResult.Saved(id)
    }

    /**
     * Changes an upload's title, context, modifiers and "Not for under-18s".
     * A shared one is sent again to the current friends (the video is not
     * uploaded twice). Returns false when it is not one of the logged-in
     * rider's own uploads, or the new details are not fit to send.
     */
    suspend fun edit(
        id: String,
        title: String,
        contextId: String?,
        modifierIds: List<String>,
        notForU18: Boolean,
    ): Boolean {
        val me = signers.requirePubkey().lowercase()
        var queued = false
        val found = db.withTransaction {
            val row = dao.byKey(me, "", id) ?: return@withTransaction false
            val newTitle = TutorialLink.tidyTitle(title)
            if (newTitle.isEmpty() || !fits(id, row.sport, row.trickId, contextId, modifierIds)) return@withTransaction false
            val newContext = contextId?.takeIf { it.isNotBlank() }
            val newModifiers = modifierIds.joined()
            if (newTitle == row.title && newContext == row.contextId && newModifiers == row.modifierIds && notForU18 == row.notForU18) {
                return@withTransaction true
            }
            // Strictly later than what the friends hold, even inside one second, so the update is news.
            val at = maxOf(now() / 1000, row.updatedAt + 1)
            dao.upsert(
                row.copy(title = newTitle, contextId = newContext, modifierIds = newModifiers, notForU18 = notForU18, updatedAt = at),
            )
            if (row.shared) {
                publisher.publishTutorialVideo(id, withdraw = false, expectedOwner = me)
                queued = true
            }
            true
        }
        if (queued) kick()
        return found
    }

    /**
     * Shares an upload with the rider's Kin, or takes it back from them.
     * Sharing sends it (uploading the video if it is not on Blossom);
     * unsharing sends the withdrawal and deletes the blob. Returns false when
     * it is not one of the logged-in rider's own uploads.
     */
    suspend fun setShared(id: String, shared: Boolean): Boolean {
        val me = signers.requirePubkey().lowercase()
        var queued = false
        val found = db.withTransaction {
            val row = dao.byKey(me, "", id) ?: return@withTransaction false
            if (row.shared == shared) return@withTransaction true
            // An unshare carries the same time as the edit, so it is later than the share it withdraws.
            val at = maxOf(now() / 1000, row.updatedAt + 1)
            dao.upsert(row.copy(shared = shared, updatedAt = at))
            if (shared) {
                publisher.publishTutorialVideo(id, withdraw = false, expectedOwner = me)
            } else {
                publisher.publishTutorialVideo(id, withdraw = true, at = at, blobHash = row.blobHash, server = row.serverOrNull(), expectedOwner = me)
            }
            queued = true
            true
        }
        if (queued) kick()
        return found
    }

    /**
     * Deletes one of the rider's own uploads: the row, its marks and its video
     * file. One that is shared, or still has a blob on Blossom, is withdrawn
     * from the friends who have it and its blob deleted.
     */
    suspend fun delete(id: String): Boolean {
        val me = signers.requirePubkey().lowercase()
        var queued = false
        var path: String? = null
        val found = db.withTransaction {
            val row = dao.byKey(me, "", id) ?: return@withTransaction false
            dao.delete(me, "", id)
            dao.deleteMarksFor(me, id)
            path = row.filePath
            if (row.shared || row.blobHash != null) {
                // The row is gone by the time the job runs, so the time and the blob go in the job.
                publisher.publishTutorialVideo(
                    id,
                    withdraw = true,
                    at = maxOf(now() / 1000, row.updatedAt + 1),
                    blobHash = row.blobHash,
                    server = row.serverOrNull(),
                    expectedOwner = me,
                )
                queued = true
            }
            true
        }
        path?.let { runCatching { File(it).delete() } }
        if (queued) kick()
        return found
    }

    // ---- a friend's tutorial -------------------------------------------------

    /** The playable file for a friend's tutorial if this phone already has a whole one, else null. */
    suspend fun cachedFile(from: String, id: String): String? {
        val me = signers.requirePubkey().lowercase()
        val row = dao.byKey(me, from.lowercase(), id) ?: return null
        val hash = row.blobHash ?: return null
        return cache.cached(cacheKey(me, row), hash, encrypted = row.contentKey != null)?.absolutePath
    }

    /**
     * Downloads a friend's tutorial, decrypts it and keeps it in the cache,
     * returning the playable path and the blob it is a copy of, which the
     * player holds against the row as it changes. Throws with a readable
     * message where the row makes the fetch impossible. [from] must still be
     * a friend.
     *
     * The copy is kept under the blob it came from ([cacheKey]), and the row
     * is read again once it is in place: a share pointing at another video, or
     * a withdrawal, that landed while it downloaded has already evicted what
     * it knew of, so this copy is evicted here, not left to be found later.
     */
    suspend fun fetch(from: String, id: String, onProgress: (Int) -> Unit = {}): FetchedTutorial =
        fetchExpected(from, id, expectedBlobHash = null, beforeDownload = { true }, onProgress = onProgress)

    /** A player tap authorises the captured version only, with its current content gate checked before IO. */
    suspend fun fetchExpected(
        from: String,
        id: String,
        expectedBlobHash: String?,
        beforeDownload: suspend (UploadedTutorialItem) -> Boolean,
        onProgress: (Int) -> Unit = {},
    ): FetchedTutorial {
        val me = signers.requirePubkey().lowercase()
        val sender = from.lowercase()
        val row = dao.byKey(me, sender, id) ?: throw IOException("That tutorial is gone.")
        if (friends.friend(sender) == null) throw IOException("That tutorial is no longer shared with you.")
        val hash = row.blobHash
        if (expectedBlobHash != null && hash != expectedBlobHash) throw IOException("That tutorial changed while it downloaded. Try again.")
        val url = row.blobUrl
        val key = row.contentKey?.let(ClipCrypto.ClipKey::parse)
        if (hash == null || url == null || key == null) throw IOException("That tutorial has no video to fetch.")
        if (!beforeDownload(row.toItem(me))) throw IOException("This tutorial cannot be downloaded right now.")
        // The policy check can suspend: don't start IO for a row whose tag or video changed meanwhile.
        val checked = dao.byKey(me, sender, id) ?: throw IOException("That tutorial is gone.")
        if (checked.blobHash != hash || ReportItems.filterItem(checked.toItem(me)) != ReportItems.filterItem(row.toItem(me))) {
            throw IOException("That tutorial changed while it downloaded. Try again.")
        }
        val kept = cacheKey(me, row)
        val path = cache.fetchBlob(kept, hash, url, key.keyHex, MAX_FETCH_BYTES, onProgress)
        val now = dao.byKey(me, sender, id)
        if (now == null || now.blobHash != hash) {
            cache.evict(kept)
            throw IOException(if (now == null) "That tutorial is gone." else "That tutorial changed while it downloaded. Try again.")
        }
        return FetchedTutorial(path, hash)
    }

    /**
     * "It worked for me": records it on the received tutorial and sends the
     * author the mark. Returns false for anything that is not a friend's
     * tutorial still shared with the rider. Whether the rider may say it
     * (they have landed the trick) is [dev.forgesworn.skative.core.TutorialWorkedGate]'s,
     * and the screen asks it before showing the button.
     */
    suspend fun markWorked(from: String, id: String): Boolean {
        val me = signers.requirePubkey().lowercase()
        val sender = from.lowercase()
        if (sender.isEmpty() || friends.friend(sender) == null) return false
        var queued = false
        val found = db.withTransaction {
            val row = dao.byKey(me, sender, id) ?: return@withTransaction false
            if (row.workedAt != null) return@withTransaction true
            val at = now() / 1000
            dao.setWorkedAt(me, sender, id, at)
            publisher.publishTutorialWorked(sender, id, withdraw = false, at = at, expectedOwner = me)
            queued = true
            true
        }
        if (queued) kick()
        return found
    }

    /** Takes "it worked for me" back, and tells the author. Returns false when it is not a friend's tutorial held here. */
    suspend fun unmarkWorked(from: String, id: String): Boolean {
        val me = signers.requirePubkey().lowercase()
        val sender = from.lowercase()
        if (sender.isEmpty()) return false
        var queued = false
        val found = db.withTransaction {
            val row = dao.byKey(me, sender, id) ?: return@withTransaction false
            val marked = row.workedAt ?: return@withTransaction true
            dao.setWorkedAt(me, sender, id, null)
            // Strictly later than the mark it takes back, even inside one second.
            publisher.publishTutorialWorked(sender, id, withdraw = true, at = maxOf(now() / 1000, marked + 1), expectedOwner = me)
            queued = true
            true
        }
        if (queued) kick()
        return found
    }

    /**
     * Forgets the fetched videos of friends who are no longer friends. The
     * rows stay, hidden, and come back with the friend; only the cache goes.
     * [current] is the friend list as it is now.
     */
    suspend fun onFriendsChanged(current: Set<String>) {
        val me = signers.activePubkey.value?.lowercase() ?: return
        val keep = current.mapTo(mutableSetOf()) { it.lowercase() }
        dao.received(me).filter { it.fromPubkey !in keep }.forEach { cache.evict(cacheKey(me, it)) }
    }

    // ---- receiving -----------------------------------------------------------

    override suspend fun onTutorialVideo(rumor: UnsignedEvent, sender: String, me: String) {
        ingest(rumor, sender, me)
    }

    /**
     * Stores, updates or deletes a friend's copy. Returns whether the rider's
     * list changed.
     *
     * A share is dropped when: the sender is the rider or not a Kin or Kith
     * friend; the sport is unknown; it is not newer than the copy held, or
     * than a withdrawal of it; or the sender already has
     * [TutorialsRepository.MAX_RECEIVED_PER_FRIEND] rows here. The video is
     * not fetched. A newer share replaces the row and keeps the rider's "worked
     * for me" on it; if the video behind it changed, the cached copy goes.
     *
     * A withdrawal deletes the sender's row with that `d` (and only that) and
     * its cached, decrypted file, but only if it is newer than the copy held.
     * It leaves a tombstone, so a share older than it that turns up later
     * (wraps are backdated, and arrive in any order) stays out; a newer share
     * brings the tutorial back. Both decisions go by the rumor's time.
     */
    suspend fun ingest(rumor: UnsignedEvent, sender: String, me: String): Boolean {
        val video = TutorialVideo.parse(rumor) ?: return false
        val owner = me.lowercase()
        val from = sender.lowercase()
        if (from == owner || friends.friend(from) == null) return false

        val nowSeconds = now() / 1000
        // Not far past now, as for a saved link: a far-future time would outrank every real update for good.
        val at = minOf(rumor.createdAt, nowSeconds + TutorialsRepository.MAX_CLOCK_SKEW_SECONDS)

        if (video.deleted) return db.withTransaction { withdraw(owner, from, video.id, at, nowSeconds) }

        val sport = Sport.fromIdOrNull(video.sport) ?: return false
        val key = video.key ?: return false
        val modifiers = video.modifiers.joined()
        // The cached file of a replaced video is evicted after the transaction, not inside it.
        var stale: String? = null
        val changed = db.withTransaction {
            val tombstone = dao.tombstone(owner, from, video.id)
            if (tombstone != null && at <= tombstone.withdrawnAt) return@withTransaction false
            val held = dao.byKey(owner, from, video.id)
            if (held != null && at <= held.updatedAt) return@withTransaction false
            if (held == null && dao.countFrom(owner, from) >= TutorialsRepository.MAX_RECEIVED_PER_FRIEND) {
                return@withTransaction false
            }
            if (held != null && held.blobHash != key.blobHash) stale = cacheKey(owner, held)
            dao.upsert(
                TutorialVideoEntity(
                    id = video.id,
                    ownerPubkey = owner,
                    fromPubkey = from,
                    title = video.title,
                    sport = sport.id,
                    trickId = video.trick,
                    contextId = video.context,
                    modifierIds = modifiers,
                    filePath = null,
                    durationMs = video.durationSeconds * 1000L,
                    width = video.width,
                    height = video.height,
                    blobHash = key.blobHash,
                    blobUrl = video.url,
                    contentKey = key.toJson().toString(),
                    shared = false,
                    notForU18 = video.contentWarningU18,
                    createdAt = held?.createdAt ?: at,
                    updatedAt = at,
                    workedAt = held?.workedAt,
                ),
            )
            // Newer than the withdrawal: the tutorial is back, and the tombstone has done its work.
            if (tombstone != null) dao.deleteTombstone(owner, from, video.id)
            true
        }
        stale?.let(cache::evict)
        return changed
    }

    /** True when a row the rider could see was removed. Runs inside a transaction. */
    private suspend fun withdraw(owner: String, from: String, id: String, at: Long, nowSeconds: Long): Boolean {
        val held = dao.byKey(owner, from, id)
        if (held != null && at <= held.updatedAt) return false
        val tombstone = dao.tombstone(owner, from, id)
        if (tombstone != null && at <= tombstone.withdrawnAt) return false
        if (held != null) {
            dao.delete(owner, from, id)
            cache.evict(cacheKey(owner, held))
        }
        dao.putTombstone(TutorialVideoTombstoneEntity(id = id, ownerPubkey = owner, fromPubkey = from, withdrawnAt = at, recordedAt = nowSeconds))
        // Bounded: old ones go, and no sender keeps more than the cap, the most recently recorded winning.
        dao.pruneTombstones(owner, nowSeconds - TutorialsRepository.TOMBSTONE_KEEP_SECONDS)
        dao.trimTombstones(owner, from, TutorialsRepository.MAX_TOMBSTONES_PER_FRIEND)
        return held != null
    }

    /**
     * A friend's "it worked for me" on one of the rider's own tutorials, or
     * taking it back. Taken only when all of these hold: the sender is a
     * friend, the mark's address is `30596:<me>:<d>`, and an own tutorial with
     * that `d` exists. One mark per friend per tutorial, and a mark (or
     * un-mark) is applied only if newer than the one held. An un-mark is kept
     * as a withdrawn row, not a deletion, so a mark older than it that is
     * opened later still loses to it. Returns whether it was taken.
     */
    override suspend fun onTutorialWorked(rumor: UnsignedEvent, sender: String, me: String): Boolean {
        val mark = TutorialWorked.parse(rumor) ?: return false
        val owner = me.lowercase()
        val from = sender.lowercase()
        if (from == owner || friends.friend(from) == null) return false
        if (mark.authorPubkey != owner) return false
        val at = minOf(rumor.createdAt, now() / 1000 + TutorialsRepository.MAX_CLOCK_SKEW_SECONDS)
        return db.withTransaction {
            if (dao.byKey(owner, "", mark.tutorialId) == null) return@withTransaction false
            val held = dao.mark(owner, mark.tutorialId, from)
            if (held != null && at <= held.at) return@withTransaction true
            dao.putMark(
                TutorialMarkEntity(ownerPubkey = owner, tutorialId = mark.tutorialId, fromPubkey = from, at = at, withdrawn = mark.deleted),
            )
            true
        }
    }

    // ---- mapping -------------------------------------------------------------

    private fun List<String>.joined(): String = distinct().sorted().joinToString(",")

    private fun fits(id: String, sport: String, trickId: String, contextId: String?, modifierIds: List<String>): Boolean =
        TutorialLink.fitsWire(id, sport, trickId, contextId.orEmpty(), modifierIds)

    /** The server the blob was uploaded to, where its delete goes; the url's host only for a row that does not say. */
    private fun TutorialVideoEntity.serverOrNull(): String? =
        blobServer ?: blobUrl?.let(dev.forgesworn.skative.protocol.BlossomAuth::serverFromUrl)

    private fun TutorialVideoEntity.toItem(me: String): UploadedTutorialItem {
        val author = fromPubkey.ifEmpty { me }
        return UploadedTutorialItem(
            id = id,
            tutorial = UploadedTutorial(
                address = TutorialWorked.address(author, id),
                title = title,
                fromPubkey = fromPubkey.takeIf { it.isNotEmpty() },
                createdAt = createdAt,
                durationMs = durationMs,
                sport = sport,
                trickId = trickId,
                contextId = contextId.orEmpty(),
                modifierIds = modifierIds.split(',').filter { it.isNotBlank() },
                shared = shared,
            ),
            authorPubkey = author,
            notForU18 = notForU18,
            filePath = filePath,
            width = width,
            height = height,
            workedAt = workedAt,
            blobHash = blobHash,
        )
    }

    /**
     * The name a friend's tutorial has in the cache: a digest of its address
     * and the blob it came from, never anything the sender chose. With the
     * blob in it, a decrypted copy of one video is never found for another
     * under the same address; a share that changes the blob evicts the old
     * name.
     */
    private fun cacheKey(owner: String, row: TutorialVideoEntity): String {
        val address = TutorialWorked.address(row.fromPubkey.ifEmpty { owner }, row.id)
        return Digests.sha256("$address|${row.blobHash.orEmpty().lowercase()}".toByteArray(Charsets.UTF_8)).toHex()
    }

    companion object {
        /** A tutorial is transcoded to this short side (a clip's is 1080). */
        const val MAX_SHORT_SIDE: Int = 720

        /**
         * The most a transcoded tutorial may weigh: refused above it, and under
         * [RemoteClipCache.MAX_CLIP_BYTES] with room for the encryption's
         * overhead.
         */
        const val MAX_UPLOAD_BYTES: Long = 200L * 1024 * 1024

        /** As much of a friend's tutorial as this phone will write: the cache's own ceiling. */
        const val MAX_FETCH_BYTES: Long = RemoteClipCache.MAX_CLIP_BYTES
    }
}
