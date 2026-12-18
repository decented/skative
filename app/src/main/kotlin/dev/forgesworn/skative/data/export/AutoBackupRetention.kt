package dev.forgesworn.skative.data.export

import java.util.concurrent.atomic.AtomicLong

/**
 * Naming, ordering and cleanup for the files an automatic backup writes
 * (decisions-v0.2 §35 session 4, decision 3), and the temporary-file dance
 * that keeps a half-written one from ever being mistaken for a real backup
 * (review round 1, P2-4).
 *
 * Only ever names a file whose own name carries [PREFIX]: that is what keeps
 * a rider's own file in the same folder -- a `.nomedia`, a Nextcloud marker,
 * an unrelated zip they dropped in there themselves -- untouched. Pure, with
 * no [BackupTarget] or device involved, so it can be tested as a plain
 * function of a file listing.
 */
object AutoBackupRetention {

    /** The filename prefix [AutoBackupRunner] writes under. */
    const val PREFIX = "skative-auto-"

    /**
     * The suffix a file carries while it is being written and verified,
     * before [BackupTarget.rename] -- `.part.zip`, not `.zip.part`: a name
     * ending in `.part` does not carry the extension a `application/zip`
     * mime type implies, and Android's document providers will silently
     * rename `X.zip.part` to `X.zip.part.zip` on create to fix that up,
     * which then makes every later [BackupTarget.read]/[BackupTarget.rename]
     * of the name we asked for fail to find anything (the bug this shape
     * fixes: the provider will not touch a name that already ends `.zip`).
     */
    const val PART_SUFFIX = ".part.zip"

    /** How many completed backups a folder keeps, newest first. */
    const val KEEP = 2

    /** How long a `.part.zip` file is left alone before it is assumed abandoned (a crashed or killed run). */
    const val STALE_PART_AGE_MS = 24L * 60 * 60 * 1000L

    private val NAME_PATTERN = Regex("""^(\d+)-(\d+)(?:\.part)?\.zip$""")

    /** A monotonic tiebreaker, so two writes in the same millisecond still sort and never collide. */
    private val sequence = AtomicLong(0)

    /**
     * A new file's name: `skative-auto-<epoch millis>-<sequence>.zip`.
     *
     * Millis plus a per-process sequence rather than a formatted date: it is
     * already fixed-width and sorts lexicographically the same as
     * numerically (safe until the year 2286), and [timestampOf] can read it
     * straight back with `toLong()` rather than a date parser -- what
     * `COLUMN_LAST_MODIFIED` promised and, on at least one provider, did not
     * reliably deliver (review round 1, P1-3).
     */
    fun fileNameFor(at: Long, prefix: String = PREFIX): String = "$prefix$at-${sequence.getAndIncrement()}.zip"

    /**
     * The temporary name [fileNameFor]'s result is written and verified
     * under first: the `.zip` moves to the end (`<base>.part.zip`) rather
     * than being appended to (`<base>.zip.part`), so the name already ends
     * in the extension the zip mime type implies and no provider has reason
     * to mangle it further.
     */
    fun partNameFor(name: String): String = "${name.removeSuffix(".zip")}$PART_SUFFIX"

    /** The `at` this name (or its `.part.zip` form) was minted with, or null if it does not match [fileNameFor]'s shape. */
    fun timestampOf(name: String, prefix: String = PREFIX): Long? = parse(name, prefix)?.timestamp

    private data class BackupName(val name: String, val timestamp: Long, val sequence: Long)

    private fun parse(name: String, prefix: String): BackupName? {
        if (prefix.isEmpty() || !name.startsWith(prefix)) return null
        val match = NAME_PATTERN.matchEntire(name.removePrefix(prefix)) ?: return null
        val timestamp = match.groupValues[1].toLongOrNull() ?: return null
        val sequence = match.groupValues[2].toLongOrNull() ?: return null
        return BackupName(name, timestamp, sequence)
    }

    /**
     * Names, among [files], that should be deleted: every completed
     * (non-`.part.zip`) [prefix]-named file but the newest [keep], ordered by the
     * timestamp embedded in the name -- not [BackupTargetFile.lastModifiedAt],
     * which a provider can hand back as zero, stale or simply wrong (review
     * round 1, P1-3). Only names in the generated format count. A rider's
     * own file can start with the same prefix in a shared folder.
     *
     * [justWritten], the zip this run has just made, is always one of the
     * kept: a clock set back since the last run gives it an older timestamp
     * than files already there, and retention must never delete the backup it
     * was run to protect.
     */
    fun toDelete(files: List<BackupTargetFile>, prefix: String = PREFIX, keep: Int = KEEP, justWritten: String? = null): List<String> =
        files
            .filterNot { it.name.endsWith(PART_SUFFIX) }
            .mapNotNull { parse(it.name, prefix) }
            .sortedWith(
                compareByDescending<BackupName> { it.name == justWritten }
                    .thenByDescending { it.timestamp }
                    .thenByDescending { it.sequence },
            )
            .drop(keep)
            .map { it.name }

    /**
     * `.part.zip` files old enough that the run that made them is not coming
     * back to finish it -- the process was killed, or the app was
     * force-stopped, between the write and the rename. Retention otherwise
     * leaves a `.part.zip` alone: it might be another run finishing right
     * now.
     */
    fun staleParts(
        files: List<BackupTargetFile>,
        now: Long,
        prefix: String = PREFIX,
        maxAgeMs: Long = STALE_PART_AGE_MS,
    ): List<String> =
        files
            .filter { it.name.endsWith(PART_SUFFIX) }
            .mapNotNull { parse(it.name, prefix) }
            .filter { now - it.timestamp > maxAgeMs }
            .map { it.name }
}
