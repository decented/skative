package dev.forgesworn.skative.data.export

import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.media.MediaStorage
import java.io.File
import java.io.OutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Writes the whole local scrapbook to a zip (decisions-v0.2 §7, spec §28):
 * `manifest.json` plus every clip, thumbnail and sticker file. Nothing here
 * talks to a relay -- this is the offline backup an uninstall would otherwise
 * destroy.
 */
class ScrapbookExporter(
    private val db: SkativeDatabase,
    private val mediaStorage: MediaStorage,
) {

    /** [missingClipIds]: clips whose video was not on this phone, so the backup holds their rows but no video. */
    data class ExportSummary(val claims: Int, val clips: Int, val parts: Int = 0, val missingClipIds: List<String> = emptyList())

    /**
     * Everything [export] writes, minus the media files -- the database
     * content on its own. [BackupFingerprint] hashes this (with a fixed
     * [exportedAt], since that timestamp is not itself a fact about the
     * scrapbook) to tell "nothing has changed" apart from "something has"
     * (decisions-v0.2 §35 session 4, decision 2; review round 1, P1-1): media
     * files are content-addressed by every row that names one (a sha256, a
     * blob hash), so a manifest that has not changed means no media changed
     * either.
     */
    suspend fun buildManifest(enabledSports: Set<String>, exportedAt: Long): ScrapbookManifest =
        withContext(Dispatchers.IO) {
            val sourceVideos = db.sourceVideoDao().all()
            val clips = db.clipDao().all()
            val sessions = db.sessionDao().all()
            val spots = db.spotDao().all()
            val claims = db.claimDao().all()
            val goals = db.trickGoalDao().all()
            // §15's trains, so a restored phone has the runs the claims were cut
            // from and not just the claims. The clip files ride along like any
            // other clip's: a train's whole-run clip is an ordinary `clips` row.
            val trains = db.trainDao().all()
            val trainSegments = db.trainSegmentDao().all()
            // §19's game of SKATE by post: three tables `GameTables.kt` built
            // "for the export" and nothing had actually read until now, so a
            // rider's game was backed up as if it did not exist.
            val games = db.gameDao().all()
            val gameMoves = db.gameMoveDao().all()
            val gameAngleRequests = db.gameAngleRequestDao().all()
            // Both riders' snapshots for a both-bags game (§19a): the
            // opponent's arrived once, in the wrap that carried it.
            val gameBags = db.gameBagDao().all()
            // The friends door (§5). These four are in the zip because they are
            // the rows a restored phone cannot get back off a relay: a friend's
            // shared secret was derived from a scan that happened once, and the
            // content key for every clip they sent arrived once, inside the wrap
            // that carried it. Spot records, flags and calendar events are
            // deliberately not here -- they are public and they re-fetch.
            val friends = db.friendDao().allIncludingRemoved()
            val remoteClaims = db.remoteClaimDao().all()
            // A friend's trains (§35 session 4, item 7a): the same reason
            // `remoteClaims` is here -- the key that opens one arrives once, in
            // the wrap that carried it, and never again.
            val remoteTrains = db.remoteTrainDao().all()
            val vouches = db.vouchDao().all()
            val sponsorships = db.sponsorshipDao().all()
            // And the last two the app writes and the manifest had never heard
            // of: an offer's content key came in one gift wrap and is never sent
            // again, and who was at a session is a note with no relay copy at all.
            val clipOffers = db.clipOfferDao().all()
            val sessionAttendees = db.sessionAttendeeDao().all()
            // Tombstones for a game deleted outright (§35 session 4, item 7c),
            // so a restore cannot bring one back to life.
            val deletedGames = db.deletedGameDao().all()
            // The rider's own saved YouTube links (§32, §35 session 11). The
            // query is own saves only; what a friend shared stays theirs.
            val tutorialLinks = db.tutorialLinkDao().all()
            // The rider's lines (§25o): their own scrapbook, and no relay has them.
            val lines = db.lineDao().all()
            val lineSegments = db.lineSegmentDao().all()
            // The rider's uploaded tutorial videos (§29a). The query is own
            // uploads only; what a friend shared comes back when they send it.
            val tutorialVideos = db.tutorialVideoDao().all()

            ScrapbookManifest(
                exportedAt = exportedAt,
                enabledSports = enabledSports.toList(),
                sourceVideos = sourceVideos.map { it.toManifest() },
                clips = clips.map { it.toManifest() },
                sessions = sessions.map { it.toManifest() },
                spots = spots.map { it.toManifest() },
                claims = claims.map { it.toManifest() },
                goals = goals.map { it.toManifest() },
                trains = trains.map { it.toManifest() },
                trainSegments = trainSegments.map { it.toManifest() },
                games = games.map { it.toManifest() },
                gameMoves = gameMoves.map { it.toManifest() },
                gameAngleRequests = gameAngleRequests.map { it.toManifest() },
                gameBags = gameBags.map { it.toManifest() },
                friends = friends.map { it.toManifest() },
                remoteClaims = remoteClaims.map { it.toManifest() },
                vouches = vouches.map { it.toManifest() },
                sponsorships = sponsorships.map { it.toManifest() },
                clipOffers = clipOffers.map { it.toManifest() },
                sessionAttendees = sessionAttendees.map { it.toManifest() },
                remoteTrains = remoteTrains.map { it.toManifest() },
                deletedGames = deletedGames.map { it.toManifest() },
                tutorialLinks = tutorialLinks.map { it.toManifest() },
                lines = lines.map { it.toManifest() },
                lineSegments = lineSegments.map { it.toManifest() },
                tutorialVideos = tutorialVideos.map { it.toManifest() },
                parts = db.partDao().all().map { it.copy(filePath = "", posterPath = it.posterPath?.let { "" }) },
                remoteParts = db.remotePartDao().all(),
                partWithdrawals = db.remoteWithdrawalDao().all().filter { dev.forgesworn.skative.protocol.SkativePart.parseAddress(it.address) != null }
                    .map { ManifestPartWithdrawal(it.owner, it.address, it.withdrawnAt, it.recordedAt) },
            )
        }

    /**
     * [identity] is written into the zip as `identity.json` when it is given:
     * the pubkey the scrapbook belongs to, and never a key (§45).
     */
    suspend fun export(
        outputStream: OutputStream,
        enabledSports: Set<String>,
        identity: BackupIdentity? = null,
        now: Long = System.currentTimeMillis(),
        includeArchivedTakes: Boolean = false,
    ): ExportSummary = exportSnapshot(outputStream, buildManifest(enabledSports, now), identity, includeArchivedTakes)

    /** Automatic backups must write the same manifest they fingerprinted, even during an edit. */
    internal suspend fun exportSnapshot(
        outputStream: OutputStream,
        snapshot: ScrapbookManifest,
        identity: BackupIdentity?,
        includeArchivedTakes: Boolean = false,
    ): ExportSummary = withContext(Dispatchers.IO) {
        val takes = if (includeArchivedTakes) db.sourceVideoDao().all().mapNotNull { source ->
            if (ScrapbookZip.mediaEntry("takes/${source.id}.mp4") == null) return@mapNotNull null
            val file = mediaStorage.takeFile(source.id)
            if (!file.isFile) null else source.id to (file to source.quickKeepRoll)
        }.toMap() else emptyMap()
        val manifest = if (takes.isEmpty()) snapshot else snapshot.copy(sourceVideos = snapshot.sourceVideos.map {
            it.copy(quickKeepRoll = takes[it.id]?.second)
        })
        // Read again rather than threaded through buildManifest: that one is
        // deliberately manifest-only (see its own doc comment), and the raw
        // rows are only needed here, to find each clip's on-device files.
        val filesByClipId = db.clipDao().all().associateBy { it.id }
        val tutorialFiles = db.tutorialVideoDao().all().associate { it.id to (it.filePath?.let(::File) ?: mediaStorage.tutorialFile(it.id)) }

        val extras = identity?.let { mapOf(BackupIdentity.ENTRY to it.encodeToBytes()) }.orEmpty()

        val partFiles = db.partDao().all().associate { it.id to (File(it.filePath) to it.posterPath?.let(::File)) }
        val missingClips = ScrapbookZip.write(outputStream, manifest, extras, tutorialFileFor = { tutorialFiles[it] }, partFilesFor = { partFiles[it] }, takeFileFor = { takes[it]?.first }) { clipId ->
            val clip = filesByClipId.getValue(clipId)
            ExportMediaFiles(
                clip = File(clip.filePath),
                thumb = File(clip.thumbnailPath),
                sticker = mediaStorage.stickerFile(clipId),
            )
        }

        ExportSummary(claims = manifest.claims.size, clips = manifest.clips.size, parts = manifest.parts.size, missingClipIds = missingClips)
    }
}
