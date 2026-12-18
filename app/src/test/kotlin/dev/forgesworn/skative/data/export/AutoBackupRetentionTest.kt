package dev.forgesworn.skative.data.export

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Which of a folder's files the automatic backup gets to remove
 * (decisions-v0.2 §35 session 4, decision 3), and the `.part` housekeeping
 * that goes with writing under a temporary name first (review round 1,
 * P1-3, P2-4).
 */
class AutoBackupRetentionTest {

    private fun file(name: String, at: Long) = BackupTargetFile(name, at)

    /** `skative-auto-<at>-<n>.zip`, matching [AutoBackupRetention.fileNameFor]'s own shape. */
    private fun zipName(at: Long, n: Int) = "${AutoBackupRetention.PREFIX}$at-$n.zip"

    @Test
    fun `two riders and an older backup can use the same folder`() {
        val alice = "skative-rider-alice-auto-"
        val bob = "skative-rider-bob-auto-"
        val oldest = AutoBackupRetention.fileNameFor(1, alice)
        val other = AutoBackupRetention.fileNameFor(1, bob)
        val part = AutoBackupRetention.partNameFor(oldest)
        val names = listOf(oldest, AutoBackupRetention.fileNameFor(2, alice),
            AutoBackupRetention.fileNameFor(3, alice), other, AutoBackupRetention.partNameFor(other),
            AutoBackupRetention.fileNameFor(1), part).map { file(it, 0) }
        assertEquals(listOf(oldest), AutoBackupRetention.toDelete(names, alice))
        assertEquals(listOf(part), AutoBackupRetention.staleParts(names, Long.MAX_VALUE, alice))
    }

    @Test
    fun `equal timestamps use the numeric sequence regardless of folder order`() {
        val files = listOf(9, 11, 10).map { file(zipName(42, it), 0) }
        assertEquals(listOf(zipName(42, 9)), AutoBackupRetention.toDelete(files))
    }

    @Test
    fun `a clock set back never deletes the zip just written`() {
        val earlier = zipName(100, 0)
        val latest = zipName(200, 1)
        val justWritten = zipName(50, 2)
        val files = listOf(file(earlier, 0), file(latest, 0), file(justWritten, 0))

        val deleted = AutoBackupRetention.toDelete(files, justWritten = justWritten)

        assertEquals(listOf(earlier), deleted)
    }

    @Test
    fun `fewer than the keep count deletes nothing`() {
        val files = listOf(file(zipName(1, 0), 0), file(zipName(2, 0), 0))

        assertTrue(AutoBackupRetention.toDelete(files).isEmpty())
    }

    @Test
    fun `only the newest two are kept, oldest first to go`() {
        val files = listOf(file(zipName(1, 0), 0), file(zipName(2, 0), 0), file(zipName(3, 0), 0))

        assertEquals(listOf(zipName(1, 0)), AutoBackupRetention.toDelete(files))
    }

    @Test
    fun `a file this feature did not write is never named, however old`() {
        val files = listOf(
            file(zipName(1, 0), 0),
            file(zipName(2, 0), 0),
            file(zipName(3, 0), 0),
            file("my-own-notes.txt", 0),
            file(".nomedia", 0),
        )

        val toDelete = AutoBackupRetention.toDelete(files)
        assertEquals(listOf(zipName(1, 0)), toDelete)
        assertTrue("my-own-notes.txt" !in toDelete)
        assertTrue(".nomedia" !in toDelete)
    }

    @Test
    fun `a custom keep count is honoured`() {
        val files = listOf(file(zipName(1, 0), 0), file(zipName(2, 0), 0), file(zipName(3, 0), 0))

        assertEquals(emptyList(), AutoBackupRetention.toDelete(files, keep = 3))
        assertEquals(
            listOf(zipName(1, 0), zipName(2, 0)),
            AutoBackupRetention.toDelete(files, keep = 1).sorted(),
        )
    }

    /**
     * The review round 1, P1-3 bug: retention used to sort by
     * `BackupTargetFile.lastModifiedAt`, which a provider can hand back as
     * zero or otherwise unreliable for every file, including the one just
     * written -- deleting the backup that had just been made. Ordering now
     * comes only from the timestamp embedded in the name.
     */
    @Test
    fun `all-zero mtimes still keep the newest by name, not an arbitrary one`() {
        val files = listOf(
            file(zipName(3_000, 0), 0),
            file(zipName(1_000, 0), 0),
            file(zipName(2_000, 0), 0),
        )

        assertEquals(listOf(zipName(1_000, 0)), AutoBackupRetention.toDelete(files))
    }

    @Test
    fun `a shared prefix alone never authorises deleting an unrecognised file`() {
        val files = listOf(
            file(zipName(0, 0), 999),
            file(zipName(1, 0), 999),
            file(zipName(2, 0), 999),
            file("${AutoBackupRetention.PREFIX}not-a-real-name.zip", 999),
            file("${AutoBackupRetention.PREFIX}notes.txt", 999),
            file("${AutoBackupRetention.PREFIX}mine.part.zip", 999),
        )

        assertEquals(listOf(zipName(0, 0)), AutoBackupRetention.toDelete(files))
        assertTrue(AutoBackupRetention.staleParts(files, Long.MAX_VALUE).isEmpty())
    }

    @Test
    fun `a part file never counts towards the completed-backup keep count`() {
        val partName = AutoBackupRetention.partNameFor(zipName(3, 0))
        val files = listOf(file(zipName(1, 0), 0), file(zipName(2, 0), 0), file(partName, 0))

        // Only two completed zips exist; a keep of 2 removes neither, and the
        // in-progress .part is not even considered.
        assertTrue(AutoBackupRetention.toDelete(files).isEmpty())
    }

    @Test
    fun `a fresh part file is left alone`() {
        val partName = AutoBackupRetention.partNameFor(zipName(1_000, 0))
        val files = listOf(file(partName, 0))

        assertTrue(AutoBackupRetention.staleParts(files, now = 1_000 + 60_000).isEmpty())
    }

    @Test
    fun `a part file older than a day is stale`() {
        val dayMs = 24L * 60 * 60 * 1000
        val partName = AutoBackupRetention.partNameFor(zipName(1_000, 0))
        val files = listOf(file(partName, 0))

        assertEquals(listOf(partName), AutoBackupRetention.staleParts(files, now = 1_000 + dayMs + 1))
    }

    @Test
    fun `staleParts never names a completed zip`() {
        val dayMs = 24L * 60 * 60 * 1000
        val files = listOf(file(zipName(1_000, 0), 0))

        assertTrue(AutoBackupRetention.staleParts(files, now = 1_000 + dayMs + 1).isEmpty())
    }

    @Test
    fun `fileNameFor is always unique across calls in the same millisecond`() {
        val a = AutoBackupRetention.fileNameFor(42)
        val b = AutoBackupRetention.fileNameFor(42)

        assertTrue(a != b)
        assertEquals(42, AutoBackupRetention.timestampOf(a))
        assertEquals(42, AutoBackupRetention.timestampOf(b))
    }
}
