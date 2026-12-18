package dev.forgesworn.skative.media.roll

import java.io.File
import java.util.UUID

/**
 * A quick keep (decisions-v0.2 §38): a take kept with **Keep & roll on**,
 * which the rider means to come back to after the session, in To sort.
 *
 * Two records say a take is waiting to be sorted. The source video's row
 * carries the roll it was kept in (`source_videos.quickKeepRoll`), and that is
 * what To sort lists and what the §25m sweep is told to leave alone. But the
 * row is written *after* the file -- its sha256 and dimensions are read back
 * out of it -- and a process reaped in between would leave a take no row
 * names, which the sweep deletes three days later like any other take nobody
 * cut from. That is exactly the footage §38c says must not disappear
 * silently.
 *
 * So a note goes beside the take before the file is written,
 * `takes/<sourceVideoId>.tosort`, and is removed once the row is in. While it
 * is there the sweep will not touch the take, and the next launch reads it
 * ([recoveryOf]): a row that made it means the note is stale; no file means
 * the write never produced any footage; a file and no row is a take the rider
 * kept and would otherwise never see, and it is registered again.
 *
 * Pure and about files, like [TakeChoice], because this is the code that
 * decides whether a rider's footage still exists.
 */
internal object QuickKeep {

    // File timestamps alone cannot distinguish a quick relaunch from a mux
    // still in progress, particularly if the clock has just changed.
    private val processId = UUID.randomUUID().toString()

    /** What a note is called, after the source video's id. */
    const val MARKER_SUFFIX = ".tosort"

    /**
     * Slack for a note written by *this* process in the same second it
     * started: some filesystems keep modification times to the second, so
     * a note written just after start can read as just before it.
     */
    const val CLOCK_SLACK_MILLIS: Long = 2_000L

    /**
     * How many launches in a row a take may fail to register, *and* fail to
     * decode, before its note is let go (review 2026-09-23). Both, because
     * one launch's failure can be anything -- a full disk under SQLite, a
     * media service that was not ready -- and a note dropped over that
     * leaves a good take to the sweep. A file that has refused to decode on
     * this many launches is a mux the process died inside, which no player
     * could open either; without the note it goes on §25m's rule.
     */
    const val GIVE_UP_ATTEMPTS: Int = 5

    /**
     * Which roll the take was kept in, when the rider tapped, and how many
     * launches have already tried and failed to register it.
     */
    data class Note(
        val rollId: String,
        val keptAtMillis: Long,
        val failedAttempts: Int = 0,
        val writer: String? = processId,
    )

    /** What a note that will not read is taken to say: the take is kept, the roll is unknown. */
    const val UNKNOWN_ROLL = "unknown"

    fun markerFor(takesDir: File, sourceVideoId: String): File =
        File(takesDir, "$sourceVideoId$MARKER_SUFFIX")

    fun write(marker: File, note: Note) {
        marker.parentFile?.mkdirs()
        marker.writeText("${note.rollId}\n${note.keptAtMillis}\n${note.failedAttempts}\n${note.writer.orEmpty()}")
    }

    /** The note, or null when it is empty or not one of ours. */
    fun read(marker: File): Note? = runCatching {
        val lines = marker.readLines()
        val rollId = lines.getOrNull(0)?.trim().orEmpty()
        val keptAt = lines.getOrNull(1)?.trim()?.toLongOrNull()
        val failed = lines.getOrNull(2)?.trim()?.toIntOrNull() ?: 0
        val writer = lines.getOrNull(3)?.trim()?.takeIf { it.isNotEmpty() }
        if (rollId.isEmpty() || keptAt == null) null else Note(rollId, keptAt, failed, writer)
    }.getOrNull()

    /** Every note in [takesDir]. */
    fun markers(takesDir: File): List<File> =
        takesDir.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(MARKER_SUFFIX) }

    /** The source ids a note is standing guard over, for [TakeSweep]. */
    fun guarded(takesDir: File): Set<String> =
        markers(takesDir).mapTo(mutableSetOf()) { it.name.removeSuffix(MARKER_SUFFIX) }

    /** What the launch does with one note. */
    enum class Recovery {
        /** The note has done its job, or never had one: it goes, and the take (if any) is untouched. */
        DROP,

        /** A take the rider kept that no row names: registered again, into To sort. */
        REGISTER,

        /** Possibly still being written by this very process. Left alone until a later launch. */
        WAIT,
    }

    /**
     * A note from this process may still be waiting for its writer to create
     * the take, so check its origin before treating a missing file as stale.
     * Fall back to the old clock rule for older and incomplete notes.
     */
    fun recoveryOf(
        hasRow: Boolean,
        hasTake: Boolean,
        noteModifiedAt: Long,
        processStartedAt: Long,
        writer: String? = null,
    ): Recovery {
        val writing = writer?.let { it == processId } ?: (noteModifiedAt >= processStartedAt - CLOCK_SLACK_MILLIS)
        return when {
            hasRow -> Recovery.DROP
            writing -> Recovery.WAIT
            !hasTake -> Recovery.DROP
            else -> Recovery.REGISTER
        }
    }

    /**
     * Return the updated note, or null after consecutive failed decodes.
     * A registration failure with playable footage (e.g. a full database)
     * breaks the streak, even if the next launch cannot read that footage.
     */
    fun afterFailure(note: Note, takeDecodes: Boolean): Note? = when {
        takeDecodes -> note.copy(failedAttempts = 0)
        note.failedAttempts >= GIVE_UP_ATTEMPTS - 1 -> null
        else -> note.copy(failedAttempts = note.failedAttempts + 1)
    }

    /**
     * Which takes left To sort between two readings of it (§38c, review
     * 2026-09-23): tagged, built into a train or discarded. Their files are
     * touched so §25m's few days start when the rider sorted them, not when
     * they were kept -- a take tagged a week after the session would
     * otherwise be swept at the very next launch.
     */
    fun leftToSort(before: Set<String>, after: Set<String>): Set<String> = before - after
}
