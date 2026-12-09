package dev.forgesworn.skative.data.export

import java.io.InputStream
import java.io.OutputStream

/**
 * Where an automatic backup writes to (decisions-v0.2 §35 session 4).
 *
 * Target-agnostic on purpose: the one implementation today, [SafFolderTarget],
 * is a Storage Access Framework folder the rider picked once. Bothy is a
 * later target that plugs into the same operations -- write, read, rename,
 * list, delete -- with nothing here changing.
 *
 * A lost permission (the rider revoked it, moved the folder, uninstalled the
 * cloud app that owned it) is for an implementation to surface as a thrown
 * exception, which [AutoBackupRunner] turns into a failure to report, never a
 * crash.
 */
interface BackupTarget {

    /** Stable id for this target, e.g. the SAF tree uri as a string. */
    val id: String

    /** What Settings shows for it, e.g. the folder's own name. */
    val label: String

    /**
     * Streams one file named [fileName] into the target, and returns the name
     * the target actually holds it under.
     *
     * [body] is handed the open stream to write to; nothing about the backup
     * is held whole in memory on the way there; a target that has to buffer
     * to make that true is a target implementation detail, not this
     * interface's problem.
     *
     * The returned name is not guaranteed to equal [fileName]: a provider is
     * free to mint its own display name for what it was asked to create --
     * Android's document providers, for one, will silently append the
     * extension their declared mime type implies onto a name that does not
     * already end in it. A caller must use what comes back, not what it
     * asked for, for every later [read], [rename] or [delete] of this file.
     */
    suspend fun write(fileName: String, body: suspend (OutputStream) -> Unit): String

    /**
     * Reads one file back, or null if [fileName] is not there.
     *
     * [AutoBackupRunner] uses this to reopen what it just wrote -- from the
     * target, not from anything held locally -- and check that the bytes the
     * folder actually kept are a real backup before the rider's name for it
     * changes (review round 1, P2-4): a cloud sync that truncates or corrupts
     * a file on the way up is not rare enough to skip checking for.
     */
    suspend fun read(fileName: String): InputStream?

    /**
     * Renames a file this target holds, atomically where the target can make
     * that true, and returns the name the target actually holds it under
     * afterwards -- again not guaranteed to equal [toName], for the same
     * reason [write]'s return is not guaranteed to equal the name it was
     * asked for. [AutoBackupRunner] writes under a temporary name and only
     * renames to the real one once [read] has confirmed it, so a reader of
     * the folder never sees a half-written file under a real backup's name.
     */
    suspend fun rename(fromName: String, toName: String): String

    /** Every file this target currently holds, for [AutoBackupRetention] to choose from. */
    suspend fun list(): List<BackupTargetFile>

    /** Removes one file this target wrote. A name [list] never returned is simply a no-op. */
    suspend fun delete(fileName: String)
}

/** One file a [BackupTarget] holds: its name, and when it was last written. */
data class BackupTargetFile(val name: String, val lastModifiedAt: Long)
