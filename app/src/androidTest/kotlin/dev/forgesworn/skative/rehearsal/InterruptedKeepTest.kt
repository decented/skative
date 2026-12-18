package dev.forgesworn.skative.rehearsal

import android.media.MediaExtractor
import androidx.test.platform.app.InstrumentationRegistry
import dev.forgesworn.skative.data.ScrapbookRepository
import dev.forgesworn.skative.data.recoverQuickKeeps
import dev.forgesworn.skative.media.roll.*
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.nio.ByteBuffer

/** Reproduce death between a real Android mux and the Room write without filming anyone. */
class InterruptedKeepTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun stopAfterMux() = runBlocking<Unit> {
        val fixture = RiderFixture('d')
        val extractor = MediaExtractor()
        val ring = RollRing(2_000_000)
        try {
            extractor.setDataSource(fixture.video.path)
            extractor.selectTrack(0)
            val buffer = ByteBuffer.allocate(256 * 1024)
            while (true) {
                val length = extractor.readSampleData(buffer, 0)
                if (length < 0) break
                val sample = ByteArray(length)
                buffer.position(0)
                buffer.get(sample)
                ring.add(RollSample(RollTrack.VIDEO, extractor.sampleTime, extractor.sampleFlags, sample))
                if (!extractor.advance()) break
            }
            val selection = KeepPlan.select(ring.snapshot(), 1_000_000, 1_000_000)
            val kept = RollRecorder.Kept(RollMuxPlan.of(selection), extractor.getTrackFormat(0), null, 0, 320, 240)
            val marker = QuickKeep.markerFor(fixture.media.takesDir, "keep")
            QuickKeep.write(marker, QuickKeep.Note("roll", System.currentTimeMillis()))
            RollWriter(context).writeTake(kept, fixture.media.takeFile("keep"))
        } finally { extractor.release() }
    }

    @Test fun recoverOnNextStart() = runBlocking<Unit> {
        val fixture = RiderFixture('d')
        val media = fixture.media
        val library = RollLibrary(context, media)
        fixture.withDb { db ->
            val repository = ScrapbookRepository(db)
            check(repository.toSortIds().isEmpty())
            // Reject the registration without exhausting the phone's real storage.
            val sql = db.openHelper.writableDatabase
            sql.execSQL("""CREATE TRIGGER reject_keep BEFORE INSERT ON source_videos
                BEGIN SELECT RAISE(ABORT, 'simulated write failure'); END""")
            try {
                recoverQuickKeeps(media, db, library, repository, System.currentTimeMillis())
                check(repository.toSortIds().isEmpty())
                check(QuickKeep.read(media.quickKeepMarkers().single())?.failedAttempts == 0)
                check(library.decodes(media.takeFile("keep")))
            } finally {
                sql.execSQL("DROP TRIGGER reject_keep")
            }
            repeat(2) {
                recoverQuickKeeps(media, db, library, repository, System.currentTimeMillis())
                check(repository.toSortIds() == setOf("keep"))
                check(db.sourceVideoDao().all().single().quickKeepRoll == "roll")
                check(media.quickKeepMarkers().isEmpty())
                check(library.decodes(media.takeFile("keep")))
            }
        }
    }
}
