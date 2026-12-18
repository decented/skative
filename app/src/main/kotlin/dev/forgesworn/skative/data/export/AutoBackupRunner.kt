package dev.forgesworn.skative.data.export

import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.media.MediaStorage
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The automatic backup's actual work (decisions-v0.2 §35 session 4): decide
 * whether anything has changed, write one zip to a [BackupTarget] if so
 * (under a temporary name, verified, then renamed into place), and apply
 * retention. [dev.forgesworn.skative.data.export.AutoBackupWorker] is the
 * WorkManager glue around this, kept separate so the logic that decides
 * success, skip and failure can be unit-tested with a fake [BackupTarget] and
 * a real (in-memory) database -- no WorkManager and no Android [android
 * .content.Context] involved.
 *
 * Reuses [ScrapbookExporter], the same zip-writing path the manual export in
 * Settings already goes through -- there is exactly one place that writes a
 * scrapbook zip.
 */
class AutoBackupRunner(
    private val db: SkativeDatabase,
    private val mediaStorage: MediaStorage,
    owner: String? = null,
) {

    // A shared SAF folder can hold several accounts and backups made before account isolation.
    private val prefix = owner?.let { "skative-rider-$it-auto-" } ?: AutoBackupRetention.PREFIX

    sealed interface Outcome {
        /** Nothing had changed since [fingerprint] was last written, and the file it named is still there. */
        data class Skipped(val fingerprint: String) : Outcome

        data class Success(
            val fingerprint: String,
            val fileName: String,
            val targetLabel: String,
            val includedIdentity: Boolean,
            val summary: ScrapbookExporter.ExportSummary,
        ) : Outcome

        /** [message] is readable: a permission lost, a folder gone missing, never a stack trace. */
        data class Failed(val message: String) : Outcome
    }

    /**
     * @param lastBackupFileName the file [lastFingerprint] was written to, or
     *   null. A matching fingerprint is not enough to skip on its own -- the
     *   rider (or another app entirely) may have deleted that file since, and
     *   a fingerprint match would then skip forever with nothing in the
     *   folder to show for it (review round 1, P1-2).
     * @param lastBackupIncludedIdentity whether that same file carried a
     *   secret key, as 0.3.x could, so this run knows to prune every other zip
     *   this feature wrote rather than only the usual newest two. [identity]
     *   itself is only ever a pubkey now (§45).
     */
    suspend fun run(
        target: BackupTarget,
        enabledSports: Set<String>,
        identity: BackupIdentity?,
        lastFingerprint: String?,
        lastBackupFileName: String? = null,
        lastBackupIncludedIdentity: Boolean = false,
        now: Long = System.currentTimeMillis(),
    ): Outcome = mutex.withLock {
        try {
            val exporter = ScrapbookExporter(db, mediaStorage)
            val snapshot = exporter.buildManifest(enabledSports, now)
            val fingerprint = BackupFingerprint.compute(snapshot, target.id, identity)

            if (!lastBackupIncludedIdentity && fingerprint == lastFingerprint && lastBackupFileName != null &&
                target.list().any { it.name == lastBackupFileName }
            ) {
                // Still tidy up anything a crashed run left behind, even on a
                // quiet day where nothing else changes.
                cleanStaleParts(target, now)
                return@withLock Outcome.Skipped(fingerprint)
            }

            val wantedFinalName = AutoBackupRetention.fileNameFor(now, prefix)
            val wantedTempName = AutoBackupRetention.partNameFor(wantedFinalName)
            val written = MessageDigest.getInstance("SHA-256")
            var summary: ScrapbookExporter.ExportSummary? = null
            // The target's write/rename return what it actually named the
            // file, which is not guaranteed to be what was asked for -- use
            // that from here on, never the name minted above.
            val tempName = target.write(wantedTempName) { stream ->
                summary = exporter.exportSnapshot(DigestOutputStream(stream, written).buffered(), snapshot, identity)
            }
            val exported = checkNotNull(summary) { "The backup was not written" }
            verify(target, tempName, exported.missingClipIds.toSet(), written.digest())
            val finalName = target.rename(tempName, wantedFinalName)

            // The last zip carried a secret key (0.3.x, with the identity
            // setting on) and this one cannot: an earlier automatic zip may
            // still carry the key, and the ordinary keep-newest-2 retention
            // would happily leave one standing for as long as fewer than two
            // more backups follow. Collapsing to keep=1 removes every other
            // file this feature wrote, on the one run where that matters
            // (review round 1, P1-2) -- the fresh zip just written is the only
            // one that can be trusted not to.
            val keep = if (lastBackupIncludedIdentity) 1 else AutoBackupRetention.KEEP
            retain(target, now, keep, finalName)

            Outcome.Success(
                fingerprint = fingerprint,
                fileName = finalName,
                targetLabel = target.label,
                includedIdentity = false,
                summary = exported,
            )
        } catch (cancellation: CancellationException) {
            // Not a failure: the run was cancelled (the app was killed, the
            // worker was stopped), not something that went wrong, and
            // recording it as a failure would show the rider a false alarm
            // for work that simply never happened (review round 1, P2-6).
            throw cancellation
        } catch (t: Throwable) {
            Outcome.Failed(t.readable())
        }
    }

    /**
     * Confirms what the target actually kept under [tempName] is a real
     * backup, not a truncated or corrupted upload: reopens it from the
     * target itself -- not from anything held locally -- parses its manifest
     * entry (review round 1, P2-4), then reads every other entry to its end,
     * which is where the zip format checks each one's CRC, and checks every
     * clip the manifest lists has its video -- except [missingClipIds], whose
     * video was not on the phone to write. Throws, which [run] turns into a
     * reported failure, rather than renaming a file nothing could restore
     * from into the name a real backup uses.
     */
    private suspend fun verify(
        target: BackupTarget,
        tempName: String,
        missingClipIds: Set<String>,
        expectedDigest: ByteArray,
    ) = withContext(Dispatchers.IO) {
        try {
            val stream = target.read(tempName) ?: error("Could not reopen $tempName to verify it")
            val actual = MessageDigest.getInstance("SHA-256")
            val input = DigestInputStream(stream, actual).buffered(64 * 1024)
            ZipInputStream(input).use { zip ->
                var manifest: ScrapbookManifest? = null
                val clipVideos = mutableSetOf<String>()
                val buffer = ByteArray(64 * 1024)
                var entry = zip.nextEntry
                while (entry != null) {
                    if (entry.name == ScrapbookZip.MANIFEST_ENTRY) {
                        manifest = ScrapbookZip.readManifest(zip)
                    } else {
                        while (zip.read(buffer) >= 0) Unit
                        ScrapbookZip.mediaEntry(entry.name)
                            ?.takeIf { it.kind == ScrapbookZip.MediaKind.CLIP }
                            ?.let { clipVideos += it.clipId }
                    }
                    entry = zip.nextEntry
                }
                requireNotNull(manifest) { "$tempName has no manifest.json" }
                val lost = manifest.clips.map { it.id }.filter { it !in clipVideos && it !in missingClipIds }
                require(lost.isEmpty()) { "$tempName is missing ${lost.size} clip videos" }
                // ZipInputStream stops at the central directory. Include the tail too, so a
                // provider that lost only the end of the archive cannot pass verification.
                while (input.read(buffer) >= 0) Unit
                require(actual.digest().contentEquals(expectedDigest)) { "The saved backup differs from the original" }
            }
        } catch (t: Throwable) {
            // The folder does not hold a usable backup under this name;
            // best-effort clean it up now rather than wait for tomorrow's
            // stale-.part sweep.
            runCatching { target.delete(tempName) }
            throw t
        }
    }

    /** Newest-[keep] retention among completed zips, plus any `.part` file too old to still be someone's in-progress run. */
    private suspend fun retain(target: BackupTarget, now: Long, keep: Int, justWritten: String) {
        val files = target.list()
        AutoBackupRetention.toDelete(files, prefix, keep, justWritten).forEach { name -> runCatching { target.delete(name) } }
        AutoBackupRetention.staleParts(files, now, prefix).forEach { name -> runCatching { target.delete(name) } }
    }

    private suspend fun cleanStaleParts(target: BackupTarget, now: Long) {
        AutoBackupRetention.staleParts(target.list(), now, prefix).forEach { name -> runCatching { target.delete(name) } }
    }

    companion object {
        /**
         * Process-wide, not per-instance: "Back up now" and the periodic
         * schedule both eventually call [run], and WorkManager enqueuing
         * them under two different unique work names does not stop them
         * landing at the same time -- two writers finishing at once could
         * each believe their zip is the one retention should keep (review
         * round 1, P2-5).
         */
        private val mutex = Mutex()

        private fun Throwable.readable(): String =
            message?.takeIf { it.isNotBlank() } ?: (this::class.simpleName ?: "Unknown error")
    }
}
