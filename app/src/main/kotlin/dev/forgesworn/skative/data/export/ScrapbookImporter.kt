package dev.forgesworn.skative.data.export

import androidx.room.withTransaction
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.media.MediaStorage
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Only mode the MVP needs: keep everything already on the device, add what's new (spec §28). */
enum class RestoreMode { MERGE }

/** Counts of newly added rows, for the "Restored N claims" confirmation. */
data class RestoreSummary(
    val sourceVideos: Int,
    val clips: Int,
    val sessions: Int,
    val spots: Int,
    val claims: Int,
    val goals: Int,
    val trains: Int = 0,
    /** §19's game of SKATE by post, and its moves and angle requests. */
    val games: Int = 0,
    val gameMoves: Int = 0,
    val gameAngleRequests: Int = 0,
    /** The friends door (§5): the rows a relay could never hand back. */
    val friends: Int = 0,
    val remoteClaims: Int = 0,
    val vouches: Int = 0,
    val sponsorships: Int = 0,
    /** The offers inbox (§15) and who was at a session (§5). */
    val clipOffers: Int = 0,
    val sessionAttendees: Int = 0,
    /** A friend's trains, and the tombstones that came back with them (§35 session 4). */
    val remoteTrains: Int = 0,
    val deletedGames: Int = 0,
    /** The rider's own saved YouTube links (§32). */
    val tutorialLinks: Int = 0,
    /** The rider's lines (§25o). */
    val lines: Int = 0,
    /** The rider's uploaded tutorial videos (§29a). */
    val tutorialVideos: Int = 0,
    val parts: Int = 0,
    val remoteParts: Int = 0,
    val enabledSports: List<String>,
    /** Clips in the backup whose media file or source video was not there. */
    val skippedClips: Int = 0,
    /** Claims dropped because the clip or session they name was not there. */
    val skippedClaims: Int = 0,
    /** Tutorial videos dropped because their file was not there. */
    val skippedTutorials: Int = 0,
    val skippedParts: Int = 0,
    /** Claims the rider deleted on this phone since the backup was made, not brought back. */
    val skippedDeletedClaims: Int = 0,
    /**
     * The pubkey the backup says it was made under, if it says. Restoring is
     * not logging in (§45): one naming another account is refused (see
     * [BackupAdoption]). A 0.3.x zip's secret key is never kept -- see
     * [BackupIdentity.parse] and [readIdentity].
     */
    val identity: BackupIdentity? = null,
) {
    /** Whether anything in the backup had to be left out. */
    val hasSkipped: Boolean get() = skippedClips > 0 || skippedClaims > 0 || skippedTutorials > 0 || skippedParts > 0
}

/**
 * Reads a [ScrapbookExporter] zip back in, skipping rows whose ids already
 * exist and copying media files into this install's [MediaStorage] dirs.
 *
 * Media is staged, then moved into place, before taking the write transaction, so a slow
 * copy never holds the database. The final merge checks the current rows before committing;
 * if it fails, the files it moved are taken away again so a retry still treats them as missing.
 */
class ScrapbookImporter(
    private val db: SkativeDatabase,
    private val mediaStorage: MediaStorage,
) {

    /**
     * @param owner the account restoring, whose rows these become. A backup
     *   naming another account is refused with [ForeignBackupException]. Null
     *   only in tests that predate per-rider scrapbooks: rows are then taken
     *   exactly as the zip has them.
     */
    suspend fun restore(inputStream: InputStream, mode: RestoreMode = RestoreMode.MERGE, owner: String? = null): RestoreSummary =
        withContext(Dispatchers.IO) {
            val existing = db.withTransaction { existingRows() }

            val staging = java.nio.file.Files.createTempDirectory(
                mediaStorage.stagingDir.toPath(), MediaStorage.RESTORE_PREFIX,
            ).toFile()
            try {
                var plan: RestorePlan? = null
                var wanted = emptyMap<ScrapbookZip.MediaKind, Set<String>>()
                // Read the moment the first media entry arrives (a Skative zip writes it straight
                // after the manifest), so a backup from another account is refused before minutes
                // of extraction rather than after.
                var identityRead = false
                var identity: BackupIdentity? = null
                fun takeIdentity() {
                    if (identityRead || !File(staging, BackupIdentity.ENTRY).isFile) return
                    identityRead = true
                    identity = readIdentity(staging)
                    if (owner != null) BackupAdoption.check(owner, identity)
                }
                val read = ScrapbookZip.read(
                    inputStream = inputStream,
                    root = staging,
                    allowedEntries = setOf(BackupIdentity.ENTRY),
                    onManifest = { parsed ->
                        val initial = RestorePlan.of(owner?.let { BackupAdoption.reown(parsed, it) } ?: parsed, existing)
                        plan = initial
                        val clips = initial.newClipIds
                        val parts = initial.newPartIds
                        wanted = mapOf(
                            ScrapbookZip.MediaKind.CLIP to clips, ScrapbookZip.MediaKind.THUMB to clips,
                            ScrapbookZip.MediaKind.STICKER to clips, ScrapbookZip.MediaKind.PART to parts,
                            ScrapbookZip.MediaKind.PART_POSTER to parts, ScrapbookZip.MediaKind.TUTORIAL to initial.newTutorialIds,
                            ScrapbookZip.MediaKind.TAKE to initial.newSourceVideos.mapTo(mutableSetOf()) { it.id },
                        )
                    },
                    destinationFor = { entryName ->
                        if (entryName != BackupIdentity.ENTRY) takeIdentity()
                        stagedDestination(entryName, staging, wanted)
                    },
                )
                takeIdentity()
                val manifest = owner?.let { BackupAdoption.adopt(read, it, identity) } ?: read
                val withdrawals = owner?.let { BackupAdoption.withdrawals(read, it, identity) }
                val arrived = staging.listFiles().orEmpty()
                    .mapNotNull { file -> ScrapbookZip.mediaEntry(entryNameOf(file)) }
                    .filter { it.kind == ScrapbookZip.MediaKind.CLIP }
                    .mapTo(mutableSetOf()) { it.clipId }
                val arrivedTutorials = staging.listFiles().orEmpty()
                    .mapNotNull { file -> ScrapbookZip.mediaEntry(entryNameOf(file)) }
                    .filter { it.kind == ScrapbookZip.MediaKind.TUTORIAL }
                    .mapTo(mutableSetOf()) { it.clipId }
                val parts = plan?.newParts.orEmpty().associateBy { it.id }
                val sources = plan?.newSourceVideos.orEmpty().associateBy { it.id }
                val takes = mutableSetOf<String>()
                val arrivedParts = mutableSetOf<String>()
                val posters = mutableSetOf<String>()
                for (staged in staging.listFiles().orEmpty()) {
                    val entry = ScrapbookZip.mediaEntry(entryNameOf(staged)) ?: continue
                    when (entry.kind) {
                        ScrapbookZip.MediaKind.TAKE -> {
                            val source = sources[entry.clipId] ?: continue
                            val hash = staged.inputStream().use { dev.forgesworn.skative.protocol.BlossomAuth.sha256(it) }
                            // A damaged take is left out like a missing one, rather than failing
                            // every other clip in the backup with it.
                            if (hash.equals(source.sha256, ignoreCase = true)) takes += source.id
                        }
                        ScrapbookZip.MediaKind.PART -> {
                            val part = parts[entry.clipId] ?: continue
                            val hash = staged.inputStream().use { dev.forgesworn.skative.protocol.BlossomAuth.sha256(it) }
                            if (hash == part.renderSha256) arrivedParts += entry.clipId
                        }
                        ScrapbookZip.MediaKind.PART_POSTER -> if (PartPosters.valid(staged)) posters += entry.clipId
                        else -> Unit
                    }
                }
                var restoredRemoteParts = 0

                // Into place before the transaction, for the ids that are new as of now: a copy
                // across volumes can take minutes, and the database must not wait on it.
                fun planFor(rows: RestorePlan.Existing) = RestorePlan.of(manifest, rows)
                    .withArrivedMedia(arrived)
                    .withArrivedTutorials(arrivedTutorials)
                    .withArrivedParts(arrivedParts)
                val moved = mutableListOf<File>()
                try {
                    moveIntoPlace(staging, planFor(db.withTransaction { existingRows() }), posters, takes, moved)
                } catch (failure: Throwable) {
                    moved.forEach { runCatching { it.delete() } }
                    throw failure
                }

                val landed = try { db.withTransaction {
                    // A large ZIP can take minutes to extract. Keep edits and withdrawals that arrived since then.
                    val landed = planFor(existingRows())
                    val clipSources = landed.newClips.associate { it.id to it.sourceVideoId }
                    landed.newSourceVideos.forEach { source ->
                        val row = source.toEntity()
                        // Local file URIs in a ZIP belong to the exporting scrapbook. Resolve only
                        // files this restore actually installs under the receiving rider's account.
                        val file = dev.forgesworn.skative.media.roll.TakeChoice.fileAt(source.contentUri)
                        val clipId = file?.takeIf { it.extension == "mp4" }?.nameWithoutExtension
                        val uri = when {
                            source.id in takes -> mediaStorage.takeFile(source.id).toURI().toString()
                            clipId != null && clipSources[clipId] == source.id -> mediaStorage.clipFile(clipId).toURI().toString()
                            file != null || source.contentUri?.startsWith("file:", ignoreCase = true) == true -> null
                            else -> source.contentUri?.takeUnless { mediaStorage.isOwnProviderUri(it) }
                        }
                        db.sourceVideoDao().upsert(row.copy(contentUri = uri, quickKeepRoll = source.quickKeepRoll.takeIf { source.id in takes }))
                    }
                    landed.newSpots.forEach { db.spotDao().upsert(it.toEntity()) }
                    landed.newSessions.forEach { db.sessionDao().upsert(it.toEntity()) }
                    landed.newClips.forEach { db.clipDao().upsert(it.toEntity(mediaStorage)) }
                    landed.newClaims.forEach { db.claimDao().upsert(it.toEntity()) }
                    landed.newGoals.forEach { db.trickGoalDao().upsert(it.toEntity()) }
                    // Trains after claims: a segment's foreign key is its
                    // train, and the train's own row has to exist first.
                    landed.newTrains.forEach { db.trainDao().insert(it.toEntity()) }
                    landed.newTrainSegments.forEach { db.trainSegmentDao().upsert(it.toEntity()) }
                    // Lines the same way (§25o): the line first, its tricks after.
                    landed.newLines.forEach { db.lineDao().insert(it.toEntity()) }
                    landed.newLineSegments.forEach { db.lineSegmentDao().upsert(it.toEntity()) }
                    // Games before their moves and angle requests, for
                    // `trainSegments`' reason: a move's foreign key is the
                    // game, and the game's own row has to exist first.
                    landed.newGames.forEach { db.gameDao().upsert(it.toEntity()) }
                    landed.newGameMoves.forEach { db.gameMoveDao().upsert(it.toEntity()) }
                    landed.newGameAngleRequests.forEach { db.gameAngleRequestDao().upsert(it.toEntity()) }
                    landed.newGameBags.forEach { db.gameBagDao().upsert(it.toEntity()) }
                    // A backup naming nobody: what it kept the handles of but
                    // could not show is the rider's is taken down the usual
                    // way, in this transaction so it cannot be left unqueued.
                    // If it was somebody else's, the deletes fail harmlessly.
                    if (owner != null && withdrawals != null) {
                        queueWithdrawals(owner, landed.newClaims.map { it.id }.filter { it in withdrawals.claims },
                            landed.newTrains.map { it.id }.filter { it in withdrawals.trains })
                    }
                    // The friends door (§5). Additive like everything else
                    // here: a friend this device already has keeps the row it
                    // has, because the shared secret in it is the one this
                    // install is actually using.
                    landed.newFriends.forEach { db.friendDao().upsert(it.toEntity()) }
                    landed.newRemoteClaims.forEach { db.remoteClaimDao().upsert(it.toEntity()) }
                    landed.newRemoteTrains.forEach { db.remoteTrainDao().upsert(it.toEntity()) }
                    landed.newVouches.forEach { db.vouchDao().upsert(it.toEntity()) }
                    if (landed.newSponsorships.isNotEmpty()) {
                        db.sponsorshipDao().upsertAll(landed.newSponsorships.map { it.toEntity() })
                    }
                    // The offers inbox and who was at a session, additively
                    // for the friends door's reason -- and for an offer, one
                    // sharper: the row here holds the answer the rider already
                    // gave, and a backup's older PENDING copy would offer them
                    // a clip they have already accepted.
                    landed.newClipOffers.forEach { db.clipOfferDao().upsert(it.toEntity()) }
                    landed.newSessionAttendees.forEach { db.sessionAttendeeDao().upsert(it.toEntity()) }
                    // The tombstones (§35 session 4, item 7c). `landed.games`
                    // has already dropped anything either set names, so this
                    // only ever widens what this device refuses to revive.
                    landed.newDeletedGames.forEach { db.deletedGameDao().upsert(it.toEntity()) }
                    // The rider's own saved links (§32): additive, so one this
                    // device already holds keeps the row it has.
                    landed.newTutorialLinks.forEach { db.tutorialLinkDao().upsert(it.toEntity()) }
                    // The rider's own uploaded tutorials (§29a), the same way. A restore sends
                    // nothing: a shared one reaches no friend until the rider next edits it.
                    landed.newTutorialVideos.forEach { db.tutorialVideoDao().upsert(it.toEntity(mediaStorage.tutorialFile(it.id).absolutePath)) }
                    landed.newParts.forEach { part -> db.partDao().upsert(part.copy(
                        filePath = mediaStorage.partFile(part.id).absolutePath,
                        posterPath = if (part.id in posters) mediaStorage.partPosterFile(part.id).absolutePath else null,
                    )) }
                    val nowSeconds = System.currentTimeMillis() / 1000
                    landed.partWithdrawals.forEach { withdrawal ->
                        val held = db.remoteWithdrawalDao().byAddress(withdrawal.owner, withdrawal.address)
                        val withdrawnAt = minOf(withdrawal.withdrawnAt, nowSeconds + 86_400)
                        if (held == null || held.withdrawnAt < withdrawnAt) db.remoteWithdrawalDao().upsert(
                            dev.forgesworn.skative.data.db.RemoteWithdrawalEntity(withdrawal.owner, withdrawal.address,
                                withdrawnAt,
                                // Never earlier than what is held, never in the future: a crafted backup cannot pin a tombstone.
                                maxOf(held?.recordedAt ?: 0L, minOf(withdrawal.recordedAt, nowSeconds))))
                    }
                    if (landed.partWithdrawals.isNotEmpty()) {
                        // The bounds live ingest keeps: nothing older than the keep window, and a cap per author.
                        db.remoteWithdrawalDao().prune(nowSeconds - dev.forgesworn.skative.social.TutorialsRepository.TOMBSTONE_KEEP_SECONDS)
                        landed.partWithdrawals.map { it.owner }.distinct().forEach {
                            db.remoteWithdrawalDao().trim(it, dev.forgesworn.skative.social.TutorialsRepository.MAX_TOMBSTONES_PER_FRIEND)
                        }
                    }
                    // Received parts are capped per author as live ingest caps them; the newest incoming rows win the room left.
                    val heldParts = db.remotePartDao().all().groupingBy { it.authorPubkey }.eachCount()
                    landed.newRemoteParts.groupBy { it.authorPubkey }.forEach { (author, rows) ->
                        val room = (dev.forgesworn.skative.social.PartIngest.MAX_PARTS_PER_AUTHOR - (heldParts[author] ?: 0)).coerceAtLeast(0)
                        rows.sortedByDescending { it.createdAt }.take(room).forEach { db.remotePartDao().upsert(it); restoredRemoteParts++ }
                    }
                    landed
                } } catch (failure: Throwable) {
                    // The rows rolled back, so the files moved for them go too: a retry treats them as missing.
                    withContext(kotlinx.coroutines.NonCancellable) { moved.forEach { runCatching { it.delete() } } }
                    throw failure
                }

                RestoreSummary(
                    sourceVideos = landed.newSourceVideos.size,
                    clips = landed.newClips.size,
                    sessions = landed.newSessions.size,
                    spots = landed.newSpots.size,
                    claims = landed.newClaims.size,
                    goals = landed.newGoals.size,
                    trains = landed.newTrains.size,
                    games = landed.newGames.size,
                    gameMoves = landed.newGameMoves.size,
                    gameAngleRequests = landed.newGameAngleRequests.size,
                    friends = landed.newFriends.size,
                    remoteClaims = landed.newRemoteClaims.size,
                    vouches = landed.newVouches.size,
                    sponsorships = landed.newSponsorships.size,
                    clipOffers = landed.newClipOffers.size,
                    sessionAttendees = landed.newSessionAttendees.size,
                    remoteTrains = landed.newRemoteTrains.size,
                    deletedGames = landed.newDeletedGames.size,
                    tutorialLinks = landed.newTutorialLinks.size,
                    lines = landed.newLines.size,
                    tutorialVideos = landed.newTutorialVideos.size,
                    parts = landed.newParts.size,
                    remoteParts = restoredRemoteParts,
                    enabledSports = manifest.enabledSports,
                    skippedClips = landed.skippedClips,
                    skippedClaims = landed.skippedClaims,
                    skippedTutorials = landed.skippedTutorials,
                    skippedParts = landed.skippedParts,
                    skippedDeletedClaims = landed.skippedDeletedClaims,
                    identity = identity,
                )
            } finally {
                staging.deleteRecursively()
            }
        }

    /** The withdrawal jobs for [claimIds] and [trainIds], just landed, queued as [owner]'s. */
    private suspend fun queueWithdrawals(owner: String, claimIds: List<String>, trainIds: List<String>) {
        val now = System.currentTimeMillis()
        suspend fun queue(type: dev.forgesworn.skative.social.OutboxJobType, claimId: String?, payload: String) =
            db.outboxDao().upsert(
                dev.forgesworn.skative.data.db.OutboxEntity(
                    id = java.util.UUID.randomUUID().toString(), type = type.name, claimId = claimId, payload = payload,
                    state = dev.forgesworn.skative.social.OutboxState.PENDING.name, attempts = 0, lastError = null,
                    progress = 0, createdAt = now, updatedAt = now, pubkey = owner.lowercase(),
                ),
            )
        claimIds.forEach { id ->
            val published = db.claimPublicationDao().byId(id) ?: return@forEach
            queue(dev.forgesworn.skative.social.OutboxJobType.UNPUBLISH_CLAIM, id,
                dev.forgesworn.skative.social.UnpublishPlan.payload(id, published))
        }
        trainIds.forEach { id ->
            val train = db.trainDao().byId(id) ?: return@forEach
            queue(dev.forgesworn.skative.social.OutboxJobType.UNPUBLISH_TRAIN, null,
                dev.forgesworn.skative.social.TrainUnpublishPlan.payload(
                    trainId = id,
                    train = train.train,
                    offerBlobs = train.segments.mapNotNull { it.offerBlobHash?.lowercase() }.toSet(),
                ))
        }
    }

    private suspend fun existingRows() = RestorePlan.Existing(
        sourceVideos = db.sourceVideoDao().all().mapTo(mutableSetOf()) { it.id },
        clips = db.clipDao().all().mapTo(mutableSetOf()) { it.id },
        sessions = db.sessionDao().all().mapTo(mutableSetOf()) { it.id },
        spots = db.spotDao().all().associate {
            it.id to RestorePlan.ExistingSpot(
                editedLocally = it.editedLocally,
                updatedAt = it.updatedAt,
            )
        },
        claims = db.claimDao().all().mapTo(mutableSetOf()) { it.id },
        deletedClaims = db.deletedClaimDao().ids().toSet(),
        goals = db.trickGoalDao().all().mapTo(mutableSetOf()) { it.id },
        trains = db.trainDao().all().mapTo(mutableSetOf()) { it.id },
        trainSegments = db.trainSegmentDao().all().mapTo(mutableSetOf()) { it.id },
        lines = db.lineDao().all().mapTo(mutableSetOf()) { it.id },
        lineSegments = db.lineSegmentDao().all().mapTo(mutableSetOf()) { it.id },
        games = db.gameDao().all().mapTo(mutableSetOf()) { it.id },
        gameMoves = db.gameMoveDao().all().mapTo(mutableSetOf()) {
            RestorePlan.gameMoveKey(it.gameId, it.claimAddress)
        },
        gameAngleRequests = db.gameAngleRequestDao().all().mapTo(mutableSetOf()) {
            RestorePlan.gameAngleRequestKey(it.gameId, it.moveIndex, it.askerPubkey)
        },
        gameBags = db.gameBagDao().all().mapTo(mutableSetOf()) {
            RestorePlan.gameBagKey(it.gameId, it.ownerPubkey)
        },
        friends = db.friendDao().allIncludingRemoved().mapTo(mutableSetOf()) { it.pubkey },
        remoteClaims = db.remoteClaimDao().all().mapTo(mutableSetOf()) { it.address },
        vouches = db.vouchDao().all().mapTo(mutableSetOf()) { it.id },
        sponsorships = db.sponsorshipDao().all().mapTo(mutableSetOf()) {
            RestorePlan.sponsorshipKey(it.riderPubkey, it.brandId)
        },
        clipOffers = db.clipOfferDao().all().mapTo(mutableSetOf()) { it.id },
        sessionAttendees = db.sessionAttendeeDao().all().mapTo(mutableSetOf()) {
            RestorePlan.sessionAttendeeKey(it.sessionId, it.pubkey)
        },
        remoteTrains = db.remoteTrainDao().all().mapTo(mutableSetOf()) { it.id },
        // Read before anything else touches the database, so a
        // backup's stale copy of an already-deleted game is refused
        // whether this device's own tombstone predates the restore
        // or arrives with it (§35 session 4, item 7c).
        deletedGames = db.deletedGameDao().all().mapTo(mutableSetOf()) { it.gameId },
        tutorialLinks = db.tutorialLinkDao().all().mapTo(mutableSetOf()) {
            RestorePlan.tutorialLinkKey(it.ownerPubkey, it.id)
        },
        tutorialVideos = db.tutorialVideoDao().all().mapTo(mutableSetOf()) {
            RestorePlan.tutorialVideoKey(it.ownerPubkey, it.id)
        },
        parts = db.partDao().all().mapTo(mutableSetOf()) { it.id },
        remoteParts = db.remotePartDao().all().mapTo(mutableSetOf()) { it.address },
        withdrawals = db.remoteWithdrawalDao().all().associate { (it.owner to it.address) to it.withdrawnAt },
    )

    /**
     * The identity entry, read once and taken off the disk in the same breath.
     * Only its pubkey is kept; a 0.3.x zip's entry also holds that build's
     * secret key, which is why the scrub below still matters.
     *
     * The delete is in a `finally` of its own rather than the restore's,
     * because everything between here and there -- the database transaction,
     * the file moves -- can throw, and every one of those paths used to leave
     * the rider's secret key sitting in the clear in a directory a desktop can
     * read over USB. Overwritten before it is unlinked, since unlinking a file
     * is not the same as removing what was in it.
     */
    internal fun readIdentity(staging: File): BackupIdentity? {
        val file = File(staging, BackupIdentity.ENTRY)
        if (!file.isFile) return null
        return try {
            BackupIdentity.parse(file.readText())
        } finally {
            runCatching { file.writeBytes(ByteArray(file.length().toInt())) }
            file.delete()
        }
    }

    /**
     * Where an entry is staged, or null if this restore does not want it.
     *
     * Flattened into one directory named after the entry, so the containment
     * check in [ScrapbookZip.read] has a single root to measure against and the
     * move at the end is a directory listing rather than a tree walk.
     */
    private fun stagedDestination(entryName: String, staging: File, wanted: Map<ScrapbookZip.MediaKind, Set<String>>): File? {
        if (entryName == BackupIdentity.ENTRY) return File(staging, BackupIdentity.ENTRY)
        val entry = ScrapbookZip.mediaEntry(entryName) ?: return null
        // An existing clip already has its files on disk; re-extracting them
        // would overwrite a sticker the rider has since re-cropped.
        if (entry.clipId !in wanted[entry.kind].orEmpty()) return null
        return File(staging, stagedName(entry))
    }

    private fun stagedName(entry: ScrapbookZip.MediaEntry): String =
        "${entry.kind.name}__${entry.clipId}${entry.kind.extension}"

    private fun entryNameOf(file: File): String {
        val kind = ScrapbookZip.MediaKind.entries.firstOrNull { file.name.startsWith("${it.name}__") }
            ?: return file.name
        return kind.prefix + file.name.removePrefix("${kind.name}__")
    }

    /** Moves what [plan] adds into the media dirs, recording each destination in [moved] as it lands. */
    private fun moveIntoPlace(staging: File, plan: RestorePlan, posters: Set<String>, takes: Set<String>, moved: MutableList<File>) {
        val clips = plan.newClipIds
        val sources = plan.newSourceVideos.mapTo(mutableSetOf()) { it.id }
        val tutorials = plan.newTutorialIds
        val parts = plan.newPartIds
        staging.listFiles().orEmpty().forEach { staged ->
            val entry = ScrapbookZip.mediaEntry(entryNameOf(staged)) ?: return@forEach
            val wanted = when (entry.kind) {
                ScrapbookZip.MediaKind.TAKE -> entry.clipId in takes && entry.clipId in sources
                ScrapbookZip.MediaKind.TUTORIAL -> entry.clipId in tutorials
                ScrapbookZip.MediaKind.PART -> entry.clipId in parts
                ScrapbookZip.MediaKind.PART_POSTER -> entry.clipId in parts && entry.clipId in posters
                else -> entry.clipId in clips
            }
            if (!wanted) return@forEach
            val destination = when (entry.kind) {
                ScrapbookZip.MediaKind.TAKE -> mediaStorage.takeFile(entry.clipId)
                ScrapbookZip.MediaKind.CLIP -> mediaStorage.clipFile(entry.clipId)
                ScrapbookZip.MediaKind.THUMB -> mediaStorage.thumbFile(entry.clipId)
                ScrapbookZip.MediaKind.STICKER -> mediaStorage.stickerFile(entry.clipId)
                ScrapbookZip.MediaKind.TUTORIAL -> mediaStorage.tutorialFile(entry.clipId)
                ScrapbookZip.MediaKind.PART -> mediaStorage.partFile(entry.clipId)
                ScrapbookZip.MediaKind.PART_POSTER -> mediaStorage.partPosterFile(entry.clipId)
            }
            destination.parentFile?.mkdirs()
            moved += destination
            // renameTo fails across mount points; the copy is the fallback, not
            // the normal path, because staging lives beside the media dirs.
            if (!staged.renameTo(destination)) {
                val copy = File.createTempFile("restore-", ".tmp", destination.parentFile)
                try {
                    staged.copyTo(copy, overwrite = true)
                    java.nio.file.Files.move(copy.toPath(), destination.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                } finally {
                    copy.delete()
                }
            }
        }
    }
}

/** A saved part's poster comes back only if it is a whole JPEG of a sane size: the poster has no digest to check. */
internal object PartPosters {
    const val MAX_BYTES: Long = 8L * 1024 * 1024

    fun valid(file: File): Boolean = runCatching {
        val length = file.length()
        if (length < 4 || length > MAX_BYTES) return@runCatching false
        java.io.RandomAccessFile(file, "r").use { raf ->
            val head = ByteArray(3)
            raf.readFully(head)
            val tail = ByteArray(2)
            raf.seek(length - 2)
            raf.readFully(tail)
            head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte() && head[2] == 0xFF.toByte() &&
                tail[0] == 0xFF.toByte() && tail[1] == 0xD9.toByte()
        }
    }.getOrDefault(false)
}
