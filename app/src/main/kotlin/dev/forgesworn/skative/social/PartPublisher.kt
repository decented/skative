package dev.forgesworn.skative.social

import android.util.Log
import androidx.room.withTransaction
import dev.forgesworn.skative.data.PartSourceChapter
import dev.forgesworn.skative.data.db.OutboxEntity
import dev.forgesworn.skative.data.db.PartEntity
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.net.BlossomClient
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.ClipCrypto
import dev.forgesworn.skative.protocol.Nip59
import dev.forgesworn.skative.protocol.Nip71Video
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.PartChapter
import dev.forgesworn.skative.protocol.Signer
import dev.forgesworn.skative.protocol.SkativePart
import dev.forgesworn.skative.protocol.UnsignedEvent
import dev.forgesworn.skative.protocol.Visibility
import dev.forgesworn.skative.protocol.hexToBytes
import dev.forgesworn.skative.protocol.toHex
import dev.forgesworn.skative.protocol.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.io.IOException
import java.util.UUID

fun interface PartTransport {
    suspend fun publish(event: NostrEvent): Boolean
    companion object {
        fun of(pool: RelayPool) = PartTransport { event -> pool.anyAccepted(pool.publish(event)) }
    }
}

/** A part uses the normal outbox, but owns its publication state independently of its source claims. */
class PartPublisher(
    private val db: SkativeDatabase,
    private val signers: SignerProvider,
    private val transport: PartTransport,
    private val blossom: BlossomClient,
    private val server: suspend () -> String,
    private val recipients: suspend () -> List<String>,
    private val publicAllowed: suspend () -> Boolean,
    private val cacheDir: File,
    private val now: () -> Long = System::currentTimeMillis,
) {
    @Serializable private data class PublishRequest(val revision: Long)
    /** [queuedAt] is when the withdrawal was first queued (ms); a reshuffled outbox row cannot restart its retry window. */
    @Serializable private data class Withdrawal(val part: PartEntity, val blobsOnly: Boolean = false, val queuedAt: Long = 0L)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    suspend fun share(id: String, visibility: Visibility, notForU18: Boolean = false): String? {
        val owner = signers.requirePubkey().lowercase()
        if (visibility == Visibility.PUBLIC && !publicAllowed()) throw IOException("Public sharing is off for this identity.")
        return db.withTransaction {
            val row = db.partDao().byId(id)?.takeIf { it.ownerPubkey == owner } ?: return@withTransaction null
            // A part inherits "Not for under-18s" from its sources: the rider can add it, never clear it.
            val u18 = notForU18 || u18Locked(row)
            // Confirming the audience that is already going out changes nothing, and must not
            // withdraw and re-upload a send that is part-way through.
            if (visibility != Visibility.PRIVATE && row.visibility == visibility.name && row.notForU18 == u18) {
                inFlightPublish(row)?.let { return@withTransaction it.id }
            }
            stopPublishes(id)
            if (row.visibility != visibility.name && hasTrace(row) && !hasOutstandingWithdrawal(id)) {
                val at = maxOf(now() / 1000, row.lastEventAt + 1)
                queue(OutboxJobType.UNPUBLISH_PART, row.copy(lastEventAt = at), json.encodeToString(Withdrawal(row.copy(lastEventAt = at), queuedAt = now())))
                db.partDao().upsert(row.copy(lastEventAt = at))
            }
            db.partDao().setTier(id, owner, visibility.name, u18)
            val current = db.partDao().byId(id) ?: return@withTransaction null
            if (visibility == Visibility.PRIVATE) null
            else queue(OutboxJobType.PUBLISH_PART, current, json.encodeToString(PublishRequest(current.revision)))
        }
    }

    /**
     * Whether this part must carry "Not for under-18s": a source clip is flagged now. A source that is
     * gone cannot be asked, so then the part's own saved flag stands (it was inherited when it was made).
     */
    // Out of scope: a part already shared is not re-sent when a source is flagged later; the flag applies the next time it is published.
    suspend fun u18Locked(row: PartEntity): Boolean {
        val sources = runCatching { json.decodeFromString<List<PartSourceChapter>>(row.chapters) }
            .getOrDefault(emptyList()).map { it.claimId }.distinct()
        var missing = false
        for (source in sources) {
            val claim = db.claimDao().byId(source)?.claim
            if (claim == null) missing = true else if (claim.notForU18) return true
        }
        return missing && row.notForU18
    }

    private suspend fun inFlightPublish(row: PartEntity): OutboxEntity? =
        db.outboxDao().forClaim(row.id).firstOrNull {
            it.type == OutboxJobType.PUBLISH_PART.name &&
                (it.state == OutboxState.PENDING.name || it.state == OutboxState.RUNNING.name) &&
                runCatching { json.decodeFromString<PublishRequest>(it.payload).revision }.getOrNull() == row.revision
        }

    /** Capture the traces before the row and its files can disappear. Source clips are never touched. */
    suspend fun delete(id: String) {
        val owner = signers.requirePubkey().lowercase()
        val removed = db.withTransaction {
            val row = db.partDao().byId(id)?.takeIf { it.ownerPubkey == owner } ?: return@withTransaction null
            stopPublishes(id)
            // Nothing lists a deleted part's jobs, so a withdrawal that had run out of attempts is put back
            // in the queue here: it is the only thing that can still take the shared copies down.
            db.outboxDao().forClaim(id).filter { it.type == OutboxJobType.UNPUBLISH_PART.name && it.state == OutboxState.FAILED.name }
                .forEach { db.outboxDao().upsert(it.copy(state = OutboxState.PENDING.name, attempts = 0, lastError = null, progress = 0, signerTimeouts = 0, updatedAt = now())) }
            // One full withdrawal is enough: a revived one already covers the traces on this row.
            if (hasTrace(row) && !hasOutstandingWithdrawal(id)) {
                val payload = row.copy(lastEventAt = maxOf(now() / 1000, row.lastEventAt + 1))
                queue(OutboxJobType.UNPUBLISH_PART, payload, json.encodeToString(Withdrawal(payload, queuedAt = now())))
            }
            db.partDao().delete(id)
            row
        } ?: return
        withContext(Dispatchers.IO) { File(removed.filePath).delete(); removed.posterPath?.let { File(it).delete() } }
    }

    private suspend fun stopPublishes(id: String) {
        db.outboxDao().forClaim(id).filter { it.type == OutboxJobType.PUBLISH_PART.name && it.state != OutboxState.DONE.name }
            .forEach { db.outboxDao().delete(it.id) }
    }

    private suspend fun queue(type: OutboxJobType, row: PartEntity, payload: String): String {
        val id = UUID.randomUUID().toString()
        db.outboxDao().upsert(OutboxEntity(id, type.name, row.id, payload, OutboxState.PENDING.name, 0, null, 0, now(), now(), row.ownerPubkey))
        return id
    }

    suspend fun run(job: OutboxJob, progress: suspend (Int) -> Unit) = coroutineScope {
        pendingProgress = 0
        uploadPermitted = true
        val owner = signers.requirePubkey().lowercase()
        if (job.pubkey != owner) throw IOException("This part belongs to another identity.")
        val updates = launch {
            while (isActive) {
                delay(250)
                if (job.type == OutboxJobType.PUBLISH_PART) {
                    val held = job.claimId?.let { db.partDao().byId(it) }
                    uploadPermitted = held != null && held.revision == json.decodeFromString<PublishRequest>(job.payload).revision &&
                        held.ownerPubkey == signers.activePubkey.value && held.visibility != "PRIVATE" &&
                        (held.visibility != "PUBLIC" || publicAllowed())
                }
                if (pendingProgress > 0) progress(pendingProgress)
            }
        }
        try {
            when (job.type) {
                OutboxJobType.PUBLISH_PART -> publish(job, progress)
                OutboxJobType.UNPUBLISH_PART -> {
                    val request = json.decodeFromString<Withdrawal>(job.payload)
                    try {
                        if (request.blobsOnly) deleteBlobs(request.part, signers.requireSigner()) else withdraw(request.part)
                    } catch (failure: Exception) {
                        throw keepTrying(job, request.queuedAt, failure)
                    }
                }
                else -> error("Not a part job")
            }
        } finally {
            updates.cancel()
        }
    }

    /**
     * A withdrawal for a part the rider has deleted has no screen to retry it from. For a month it goes
     * back in the queue instead of ending FAILED, as a wait for the network does; after that it fails as usual.
     */
    private suspend fun keepTrying(job: OutboxJob, queuedAt: Long, failure: Exception): Exception {
        if (failure is CancellationException || failure is FinalFailure || failure is NoNetworkYet) return failure
        val deleted = job.claimId?.let { db.partDao().byId(it) } == null
        if (!deleted || now() - (if (queuedAt > 0) queuedAt else job.createdAt) > REVIVE_WINDOW_MS) return failure
        return NoNetworkYet(failure.message ?: "This part's withdrawal will retry.").also { it.initCause(failure) }
    }

    private suspend fun hasOutstandingWithdrawal(id: String): Boolean =
        db.outboxDao().forClaim(id).any { it.type == OutboxJobType.UNPUBLISH_PART.name && it.state != OutboxState.DONE.name &&
            !json.decodeFromString<Withdrawal>(it.payload).blobsOnly }

    private suspend fun wanted(row: PartEntity): Boolean {
        if (signers.activePubkey.value?.lowercase() != row.ownerPubkey) return false
        val current = db.partDao().byId(row.id) ?: return false
        return current.revision == row.revision && current.visibility == row.visibility && current.visibility != "PRIVATE"
    }

    /** The audience is unchanged and a newer request replaced this one: the newer job carries on over the same bytes. */
    private suspend fun supersededSameTier(row: PartEntity): Boolean {
        if (signers.activePubkey.value?.lowercase() != row.ownerPubkey) return false
        val current = db.partDao().byId(row.id) ?: return false
        return current.visibility == row.visibility && current.visibility != "PRIVATE" && current.revision != row.revision
    }

    /** Stop a send that is no longer wanted. A send merely superseded for the same audience is left for its successor. */
    private suspend fun abandon(row: PartEntity, at: Long) {
        val revisedOnly = supersededSameTier(row) && (row.visibility != "PUBLIC" || publicAllowed())
        if (!revisedOnly) withdraw(row.copy(lastEventAt = at))
    }

    private suspend fun publish(job: OutboxJob, progress: suspend (Int) -> Unit) {
        val id = job.claimId ?: return
        var row = db.partDao().byId(id) ?: return
        if (row.ownerPubkey != job.pubkey || row.revision != json.decodeFromString<PublishRequest>(job.payload).revision || !wanted(row)) return
        // A partial withdrawal must finish before fresh encryption/share, including on an outbox retry.
        if (hasOutstandingWithdrawal(id))
            throw IOException("Waiting for this part's previous share to be withdrawn.")
        val tier = Visibility.valueOf(row.visibility)
        if (tier == Visibility.PUBLIC && !publicAllowed()) throw NoNetworkYet(GATE_CLOSED, reason = GATE_CLOSED)
        val signer = signers.requireSigner()
        val file = File(row.filePath)
        if (!file.isFile) throw IOException("This part's saved video is missing. Restore it from a backup.")
        if (file.length() > MAX_RENDER_BYTES) throw IOException("This part is over the 512 MB sharing limit. Make a shorter part.")
        if (withContext(Dispatchers.IO) { file.inputStream().use { dev.forgesworn.skative.protocol.BlossomAuth.sha256(it) } } != row.renderSha256)
            throw IOException("This part's saved video has changed. Restore it from a backup.")
        progress(3)
        val temp = mutableListOf<File>()
        var uploaded = row
        try {
            val heldPresence = row.blobHash?.let { hash -> row.blobServer?.let { blossom.has(hash, it) } }
            // A server that will not answer HEAD cannot confirm an interrupted PUT. Upload again rather than stick:
            // Public bytes hash the same, and a Friends part gets a fresh key with the old copy queued for removal.
            val interrupted = row.blobHash != null && !row.blobReady && heldPresence != dev.forgesworn.skative.net.BlobPresence.Present
            if (row.blobHash == null || row.blobUrl == null || heldPresence == dev.forgesworn.skative.net.BlobPresence.Gone || interrupted || (tier == Visibility.FRIENDS) != (row.contentKeyHex != null)) {
                val endpoint = server()
                val key = if (tier == Visibility.FRIENDS) ClipCrypto.randomKey() else null
                val uploadFile = if (key == null) file else encrypted(file, key, "$id.skcl").also { temp += it }
                blossom.checkUpload(uploadFile, "video/mp4", endpoint)
                if (!wanted(row)) return
                if (tier == Visibility.PUBLIC && !publicAllowed()) throw IOException("Public sharing is off for this identity.")
                val hash = withContext(Dispatchers.IO) { uploadFile.inputStream().use { dev.forgesworn.skative.protocol.BlossomAuth.sha256(it) } }
                if (row.contentKeyHex != null && row.blobHash != null && row.blobHash != hash) {
                    queue(OutboxJobType.UNPUBLISH_PART, row, json.encodeToString(Withdrawal(row, blobsOnly = true)))
                }
                uploaded = row.copy(blobHash = hash, blobUrl = dev.forgesworn.skative.protocol.BlossomAuth.blobUrl(endpoint, hash),
                    contentKeyHex = key?.toHex(), blobServer = endpoint, blobReady = false,
                    posterHash = null, posterUrl = null, posterReady = false)
                if (!record(row, uploaded)) return
                row = uploaded
                val blob = blossom.upload(uploadFile, "video/mp4", signer, endpoint, "Share a Skative part") { sent, total ->
                    if (!uploadPermitted || signers.activePubkey.value != row.ownerPubkey) throw IOException("Part sharing was stopped because its audience or identity changed.")
                    // The UI reads the outbox. Progress writes stay off the OkHttp request thread.
                    if (total > 0) pendingProgress = (5 + sent * 65 / total).toInt().coerceIn(5, 70)
                }
                pendingProgress = 0
                uploaded = row.copy(blobHash = blob.sha256, blobUrl = blob.url, blobReady = true)
                progress(70)
                val saved = db.withTransaction {
                    if (!wanted(row)) false else { db.partDao().upsert(uploaded); true }
                }
                if (!saved) { if (!supersededSameTier(row)) deleteBlobs(uploaded, signer); return }
                row = uploaded
            }
            val posterFile = row.posterPath?.let(::File)?.takeIf(File::isFile)
            val posterPresence = row.posterHash?.let { hash -> row.blobServer?.let { blossom.has(hash, it) } }
            if (posterFile != null && (row.posterHash == null || posterPresence == dev.forgesworn.skative.net.BlobPresence.Gone ||
                    (!row.posterReady && posterPresence != dev.forgesworn.skative.net.BlobPresence.Present))) {
                val key = row.contentKeyHex?.hexToBytes()
                val posterUpload = if (key == null) posterFile else encrypted(posterFile, key, "$id-poster.skcl").also { temp += it }
                val hash = withContext(Dispatchers.IO) { posterUpload.inputStream().use { dev.forgesworn.skative.protocol.BlossomAuth.sha256(it) } }
                if (row.posterHash != null && row.posterHash != hash && row.contentKeyHex != null)
                    queue(OutboxJobType.UNPUBLISH_PART, row.copy(blobHash = null, blobUrl = null), json.encodeToString(Withdrawal(row.copy(blobHash = null, blobUrl = null), true)))
                uploaded = row.copy(posterHash = hash, posterUrl = dev.forgesworn.skative.protocol.BlossomAuth.blobUrl(row.blobServer!!, hash), posterReady = false)
                if (!record(row, uploaded)) return
                row = uploaded
                val poster = blossom.upload(posterUpload, "image/jpeg", signer, row.blobServer!!, "Share a Skative part poster") { _, _ ->
                    if (!uploadPermitted || signers.activePubkey.value != row.ownerPubkey) throw IOException("Part sharing was stopped because its audience or identity changed.")
                }
                uploaded = row.copy(posterHash = poster.sha256, posterUrl = poster.url, posterReady = true)
                if (!record(row, uploaded)) { deleteBlobs(uploaded, signer); return }
                row = uploaded
            }
            if (!row.blobReady || (row.posterHash != null && !row.posterReady)) {
                // HEAD can establish that a PUT whose acknowledgement was lost did finish.
                if (heldPresence != dev.forgesworn.skative.net.BlobPresence.Present && !row.blobReady)
                    throw IOException("The server could not confirm this part's upload.")
                if (row.posterHash != null && !row.posterReady && posterPresence != dev.forgesworn.skative.net.BlobPresence.Present)
                    throw IOException("The server could not confirm this part's poster upload.")
                val ready = row.copy(blobReady = true, posterReady = row.posterHash != null)
                if (!record(row, ready)) return
                row = ready
            }
            if (!wanted(row)) return
            if (tier == Visibility.PUBLIC && !publicAllowed()) throw IOException("Public sharing is off for this identity.")
            // A source flagged after this job was queued still flags the part that goes out now.
            if (!row.notForU18 && u18Locked(row)) {
                val flagged = row.copy(notForU18 = true)
                if (!record(row, flagged)) return
                row = flagged
            }
            val at = maxOf(now() / 1000, row.lastEventAt + 1)
            val chapters = chaptersFor(row, tier)
            val part = SkativePart(row.id, row.title, row.sport, tier,
                Nip71Video.Imeta(row.blobUrl!!, "video/mp4", row.blobHash, row.posterUrl, "${row.width}x${row.height}", row.durationMs / 1000.0),
                chapters, row.hasMusic, row.notForU18,
                row.contentKeyHex?.let { ClipCrypto.ClipKey(row.blobHash!!, it) })
            if (tier == Visibility.FRIENDS) {
                val rumor = part.toUnsigned(at)
                val targets = (recipients() + row.ownerPubkey).distinct()
                // Record the logical time before any wrap can escape, including on a partial retry.
                uploaded = row.copy(lastEventAt = at)
                if (!record(row, uploaded)) return
                row = uploaded
                var failures = 0
                for ((index, recipient) in targets.withIndex()) {
                    if (!wanted(row)) { abandon(row, at + 1); return }
                    val wrap = Nip59.wrap(rumor, signer, recipient, now() / 1000)
                    if (!wanted(row)) { abandon(row, at + 1); return }
                    if (!transport.publish(wrap)) failures++
                    progress(75 + 20 * (index + 1) / targets.size)
                }
                if (failures > 0) throw IOException("$failures of ${targets.size} people did not get this part. It will retry.")
            } else {
                val manifest = signer.sign(part.toUnsigned(at))
                val signed = row.copy(manifestEventId = manifest.id, lastEventAt = at)
                if (!wanted(row)) return
                if (!publicAllowed()) throw IOException("Public sharing is off for this identity.")
                if (manifest.pubkey != row.ownerPubkey || !record(row, signed)) return
                row = signed
                if (!transport.publish(manifest)) throw IOException("No relay accepted this part. It will retry.")
                if (!wanted(row) || !publicAllowed()) { abandon(row, at + 1); return }
                val video = signer.sign(part.publicVideo(row.ownerPubkey, at + 1))
                val oldIds = videoIds(row)
                val traced = row.copy(videoEventIds = json.encodeToString((oldIds + video.id).distinct()), lastEventAt = at + 1)
                if (!wanted(row) || !publicAllowed()) { abandon(row, at + 2); return }
                if (video.pubkey != row.ownerPubkey || !record(row, traced)) return
                row = traced
                if (!transport.publish(video)) throw IOException("No relay accepted this part's video. It will retry.")
                if (!wanted(row) || !publicAllowed()) { abandon(row, at + 2); return }
                if (oldIds.isNotEmpty()) {
                    try { publicDelete(row, signer, oldIds, includeManifest = false) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Exception) { Log.w(TAG, "Old part video withdrawal will be included on Delete", failure) }
                }
            }
            db.withTransaction {
                if (wanted(row)) db.partDao().upsert(row.copy(publishedAt = at, publishedTier = tier.name))
            }
            progress(100)
        } catch (failure: Exception) {
            if (failure !is CancellationException && tier == Visibility.PUBLIC &&
                signers.activePubkey.value?.lowercase() == row.ownerPubkey && !publicAllowed()) {
                // A policy change can happen while PUT or signing approval is in flight.
                // Keep the job retryable, but remove any plaintext bytes/traces already recorded.
                withContext(NonCancellable) { withdraw(row.copy(lastEventAt = maxOf(now() / 1000, row.lastEventAt + 1))) }
            }
            throw failure
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { temp.forEach { it.delete() } }
        }
    }

    /** Updated by streaming writes; the outbox runner polls it while an upload is running. */
    @Volatile var pendingProgress: Int = 0
        private set
    @Volatile private var uploadPermitted = true

    private suspend fun record(before: PartEntity, after: PartEntity): Boolean = db.withTransaction {
        if (!wanted(before)) false else { db.partDao().upsert(after); true }
    }

    internal suspend fun chaptersFor(row: PartEntity, tier: Visibility): List<PartChapter> =
        json.decodeFromString<List<PartSourceChapter>>(row.chapters).map { chapter ->
            val publication = db.claimPublicationDao().byId(chapter.claimId)
            val wire = runCatching {
                if (publication?.publishedAt == null) return@runCatching null
                val stored = json.parseToJsonElement(publication.nostrEventJson ?: return@runCatching null).jsonObject
                when (publication.visibility) {
                    "PUBLIC" -> {
                        val event = NostrEvent.fromJson(stored)
                        if (event.pubkey != row.ownerPubkey || !event.verify()) return@runCatching null
                        dev.forgesworn.skative.protocol.SkativeClaim.parse(event)
                    }
                    "FRIENDS" -> {
                        val (rumor, author) = UnsignedEvent.rumorFromJson(stored)
                        if (author != row.ownerPubkey) return@runCatching null
                        ClipCrypto.parseFriendRumor(rumor)?.first
                    }
                    else -> null
                }
            }.getOrNull()
            val linked = wire != null && wire.id == chapter.claimId && wire.sport == chapter.sport && wire.trick == chapter.trickId &&
                (wire.visibility == Visibility.PUBLIC || (tier == Visibility.FRIENDS && wire.visibility == Visibility.FRIENDS))
            PartChapter(chapter.startMs, chapter.endMs, chapter.label, chapter.sport, chapter.trickId,
                if (linked) "30580:${row.ownerPubkey}:${chapter.claimId}" else null, linked && wire?.visibility == Visibility.PUBLIC)
        }

    private suspend fun withdraw(row: PartEntity) {
        if (row.ownerPubkey != signers.requirePubkey().lowercase()) throw IOException("This part belongs to another identity.")
        val signer = signers.requireSigner()
        if (row.contentKeyHex != null || row.publishedTier == "FRIENDS") {
            val rumor = SkativePart.withdrawal(row.id, row.lastEventAt)
            var failures = 0
            val targets = (recipients() + row.ownerPubkey).distinct()
            for (target in targets) if (!transport.publish(Nip59.wrap(rumor, signer, target, now() / 1000))) failures++
            if (failures > 0) throw IOException("The part's withdrawal did not reach $failures people. It will retry.")
        }
        // The kind 5's own time is kept: a receiver drops anything at or before it, so a re-share must be later.
        var deletedAt = row.lastEventAt
        if (row.manifestEventId != null || videoIds(row).isNotEmpty()) deletedAt = publicDelete(row, signer, videoIds(row), true)
        deleteBlobs(row, signer)
        db.withTransaction {
            val current = db.partDao().byId(row.id)
            if (current != null && current.blobHash == row.blobHash && current.lastEventAt <= row.lastEventAt) {
                db.partDao().upsert(current.copy(blobHash = null, blobUrl = null, posterHash = null, posterUrl = null,
                    contentKeyHex = null, blobServer = null, manifestEventId = null, videoEventIds = "[]",
                    blobReady = false, posterReady = false,
                    publishedAt = null, publishedTier = null, lastEventAt = maxOf(row.lastEventAt, deletedAt)))
            }
        }
    }

    /** Returns the `created_at` the deletion was signed at. */
    private suspend fun publicDelete(row: PartEntity, signer: Signer, videos: List<String>, includeManifest: Boolean): Long {
        val tags = buildList {
            videos.forEach { add(listOf("e", it)) }
            if (videos.isNotEmpty()) { add(listOf("k", "21")); add(listOf("k", "22")) }
            if (includeManifest) {
                row.manifestEventId?.let { add(listOf("e", it)) }
                add(listOf("a", SkativePart.address(row.ownerPubkey, row.id))); add(listOf("k", SkativePart.KIND.toString()))
            }
        }
        val event = signer.sign(UnsignedEvent(5, maxOf(now() / 1000, row.lastEventAt), tags, ""))
        if (signers.activePubkey.value?.lowercase() != row.ownerPubkey || event.pubkey != row.ownerPubkey)
            throw IOException("This part belongs to another identity.")
        if (!transport.publish(event)) throw IOException("No relay accepted this part's withdrawal. It will retry.")
        return event.createdAt
    }

    private suspend fun deleteBlobs(row: PartEntity, signer: Signer) {
        for (hash in listOfNotNull(row.blobHash, row.posterHash).distinct()) {
            // Blossom is content-addressed: deleting a part must not remove another saved item's shared bytes.
            if (db.partDao().otherBlobReferences(hash) > 0 || db.partDao().all().any { it.id != row.id && (it.blobHash == hash || it.posterHash == hash) }) continue
            try { row.blobServer?.let { blossom.delete(hash, it, signer, "Withdraw a Skative part") } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { Log.w(TAG, "Part blob cleanup failed", failure) }
        }
    }

    private suspend fun encrypted(file: File, key: ByteArray, name: String): File = withContext(Dispatchers.IO) {
        cacheDir.mkdirs()
        File(cacheDir, name).also { output -> file.inputStream().use { input -> output.outputStream().use { ClipCrypto.encrypt(input, it, key) } } }
    }
    private fun videoIds(row: PartEntity): List<String> = json.decodeFromString(row.videoEventIds)
    private fun hasTrace(row: PartEntity) = row.blobHash != null || row.manifestEventId != null || videoIds(row).isNotEmpty()
    companion object {
        const val MAX_RENDER_BYTES = 512L * 1024 * 1024
        const val MAX_DOWNLOAD_BYTES = MAX_RENDER_BYTES + 1024 * 1024
        private const val TAG = "PartPublisher"

        /**
         * A closed Public gate at the send is a wait, not a failure (review 0.5.2, low): it costs no
         * attempt, the job line says why, and the part goes when the guardian opens it.
         */
        private const val GATE_CLOSED = "Public sharing is off for this identity until your guardian allows it."
    }
}
