package dev.forgesworn.skative.rehearsal

import dev.forgesworn.skative.data.export.BackupIdentity
import dev.forgesworn.skative.data.export.ForeignBackupException
import dev.forgesworn.skative.data.export.ScrapbookExporter
import dev.forgesworn.skative.data.export.ScrapbookImporter
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.IOException

/** Run one phase per process. See the device rehearsal instructions. */
class TransferTest {
    @Test fun export() = runBlocking<Unit> {
        val rider = RiderFixture('c')
        rider.seed()
        rider.verify(upgraded = true)
        rider.withDb { db ->
            val summary = ScrapbookExporter(db, rider.media).export(
                rider.archive.outputStream(), setOf("skate"), BackupIdentity(rider.owner), includeArchivedTakes = true,
            )
            check(summary.missingClipIds.isEmpty() && summary.parts == 1 && summary.clips == 1)
        }
    }

    @Test fun restore() = runBlocking<Unit> {
        val other = RiderFixture('b')
        other.withDb { db ->
            val importer = ScrapbookImporter(db, other.media)
            val rejected = runCatching { importer.restore(other.archive.inputStream(), owner = other.owner) }
            check(rejected.exceptionOrNull() is ForeignBackupException)
        }
        other.verify(upgraded = true)

        val rider = RiderFixture('c')
        rider.withDb { db ->
            val importer = ScrapbookImporter(db, rider.media)
            // Simulate a transfer interrupted mid-video. Never fill the device's actual storage.
            val bytes = rider.archive.readBytes()
            val interrupted = runCatching {
                importer.restore(bytes.inputStream(0, bytes.size / 2), owner = rider.owner)
            }
            check(interrupted.exceptionOrNull() is IOException)
            check(db.clipDao().all().isEmpty() && db.claimDao().all().isEmpty())
            check(!rider.media.clipFile("same").exists())
            val summary = importer.restore(rider.archive.inputStream(), owner = rider.owner)
            check(!summary.hasSkipped && summary.identity == BackupIdentity(rider.owner))
            check(summary.claims == 1 && summary.parts == 1 && summary.clips == 1)
        }
        rider.verify(upgraded = false)
    }

    @Test fun repeatAfterRestart() = runBlocking<Unit> {
        val rider = RiderFixture('c')
        rider.verify(upgraded = false)
        rider.withDb { db ->
            val summary = ScrapbookImporter(db, rider.media).restore(rider.archive.inputStream(), owner = rider.owner)
            check(summary.clips == 0 && summary.parts == 0 && summary.claims == 0)
        }
        rider.verify(upgraded = false)
        for (letter in "ab") RiderFixture(letter).verify(upgraded = true)
    }
}
