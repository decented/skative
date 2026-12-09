package dev.forgesworn.skative.data

import android.app.Application
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.core.Line
import dev.forgesworn.skative.core.LineSegment
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.SourceVideo
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.data.db.RoomTest
import dev.forgesworn.skative.data.db.toDomain
import dev.forgesworn.skative.data.db.toEntity
import dev.forgesworn.skative.media.ClipRotation
import dev.forgesworn.skative.media.MediaStorage
import kotlinx.coroutines.test.runTest
import java.io.File
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A line is cut into its tricks one after another, and each becomes an ordinary
 * claim linked back to it (§25o, §35 session 12).
 *
 * Transformer and the frame decoder need a real device, so this puts recording
 * fakes in the saver's seams ([TrimSpan], [StickerWriter], [ClipMeasure]) and
 * watches what every cut was asked for; everything after the cut -- the clip
 * rows, the claims, the segment links -- is the real code on a real database.
 */
class LineSaverTest : RoomTest() {

    private val sourceUri: Uri = Uri.fromFile(File("/videos/take.mp4"))
    private val context get() = ApplicationProvider.getApplicationContext<Application>()
    private val media get() = MediaStorage(context)

    private data class Cut(val startMs: Long, val endMs: Long, val rotationDegrees: Int)

    /** Records every cut; [failOn] names a start time whose cut throws. */
    private class FakeTrim(var failOn: Long? = null, var onCut: (suspend () -> Unit)? = null) {
        val cuts = mutableListOf<Cut>()

        val trim: TrimSpan = { _, startMs, endMs, output, _, _, rotationDegrees, onProgress ->
            cuts += Cut(startMs, endMs, rotationDegrees)
            onCut?.invoke()
            if (startMs == failOn) error("the encoder gave up")
            output.parentFile?.mkdirs()
            output.writeBytes(ByteArray(16) { it.toByte() })
            onProgress(1f)
            output
        }
    }

    private val stickers: StickerWriter = { _, _, _, thumbnail, sticker ->
        thumbnail.parentFile?.mkdirs()
        thumbnail.writeBytes(byteArrayOf(1))
        sticker.writeBytes(byteArrayOf(2))
    }
    private val measure: ClipMeasure = { 1080 to 1920 }

    private fun saver(trim: FakeTrim) = LineSaver(
        context = context,
        lines = LinesRepository(db),
        scrapbook = ScrapbookRepository(db),
        catalogue = CatalogueRepository(context.assets),
        media = media,
        db = db,
        trim = trim.trim,
        writeStickers = stickers,
        measure = measure,
    )

    private val source = SourceVideo(
        id = "source-1",
        sha256 = UUID.randomUUID().toString().replace("-", "").repeat(2).take(64),
        durationMs = 12_000,
        width = 1080,
        height = 1920,
    )

    /** Three tricks, the obstacle changing from the stairs to the rail, saved in a deliberately jumbled order. */
    private suspend fun seedLine(rotation: Int? = null): Line {
        val sessionId = ScrapbookRepository(db).sessionFor(1_700_000_000_000, null, null)
        val line = Line(
            id = "line-1",
            sport = Sport.SKATE,
            sourceVideoId = source.id,
            sessionId = sessionId,
            createdAt = 1_700_000_000_000,
            segments = listOf(
                segment(1, 4_000, 6_000, "kickflip", "stairs"),
                segment(0, 1_000, 3_000, "ollie", "flat"),
                segment(2, 7_000, 9_000, "shove-it", "rail", Outcome.BAIL),
            ),
            rotation = rotation,
        )
        LinesRepository(db).save(line, source)
        return line
    }

    private fun segment(index: Int, start: Long, end: Long, trick: String, context: String, outcome: Outcome = Outcome.LANDED) =
        LineSegment(
            id = "seg-$index", index = index, startMs = start, endMs = end,
            trickId = trick, contextId = context, outcome = outcome,
        )

    private suspend fun runSave(trim: FakeTrim, rotation: Int = ClipRotation.NONE) =
        saver(trim).save("line-1", sourceUri, source, performedAt = 1_700_000_000_000, rotationDegrees = rotation)

    // ---- the line's source row (review P2-1) --------------------------------

    @Test
    fun `a line has its source row the moment it is saved, before any cut`() = runTest {
        seedLine()

        assertNotNull(db.sourceVideoDao().byId(source.id), "a save that dies before the first cut must leave the line finishable")
        assertEquals(source.id, LinesRepository(db).line("line-1")?.sourceVideoId)
    }

    @Test
    fun `a video imported before is reused, and the line names that row, not the fresh id`() = runTest {
        db.sourceVideoDao().upsert(source.copy(id = "older").toEntity())

        val line = seedLine()
        runSave(FakeTrim())

        assertEquals("older", LinesRepository(db).line(line.id)?.sourceVideoId)
        assertEquals(1, db.sourceVideoDao().all().size, "no second row for the same video")
        assertTrue(db.clipDao().all().all { it.sourceVideoId == "older" })
    }

    @Test
    fun `a line that has cut nothing yet survives the launch sweep`() = runTest {
        seedLine()

        assertEquals(0, ScrapbookRepository(db).removeDeadSources { true })

        assertNotNull(db.sourceVideoDao().byId(source.id))
    }

    // ---- a retry keeps the filmer's turn (review P2-2) ----------------------

    @Test
    fun `a retried trick is cut with the turn its siblings were given`() = runTest {
        seedLine()
        runSave(FakeTrim(failOn = 4_000L), rotation = 90)
        val retry = FakeTrim()

        // The line screen's "Finish saving" passes no rotation: it is not asking the filmer again.
        saver(retry).save("line-1", sourceUri, source, performedAt = 1_700_000_000_000)

        assertEquals(listOf(Cut(4_000, 6_000, 90)), retry.cuts, "only the failed trick is owed, and it stays turned")
    }

    @Test
    fun `a retry when nothing was cut before the crash still has the filmer's turn`() = runTest {
        // The save died before the first cut, so there is no sibling clip to read
        // the turn off: the line row has to be what remembers it.
        seedLine(rotation = 90)
        val retry = FakeTrim()

        saver(retry).save("line-1", sourceUri, source, performedAt = 1_700_000_000_000)

        assertEquals(3, retry.cuts.size)
        assertTrue(retry.cuts.all { it.rotationDegrees == 90 }, "turned, not left upright: ${retry.cuts}")
    }

    @Test
    fun `an explicit turn still wins over the one on the row`() = runTest {
        seedLine(rotation = 90)
        val trim = FakeTrim()

        runSave(trim, rotation = 180)

        assertTrue(trim.cuts.all { it.rotationDegrees == 180 })
    }

    // ---- order and linking ------------------------------------------------

    @Test
    fun `the tricks are cut one after another in time order`() = runTest {
        seedLine()
        val trim = FakeTrim()

        val result = runSave(trim)

        assertEquals(LineSaveResult(saved = 3, failed = emptyList()), result)
        assertEquals(
            listOf(1_000L to 3_000L, 4_000L to 6_000L, 7_000L to 9_000L),
            trim.cuts.map { it.startMs to it.endMs },
            "one cut per trick, earliest first, and no cut of the whole take",
        )
    }

    @Test
    fun `each trick becomes its own claim, linked to the line, with its own obstacle`() = runTest {
        val line = seedLine()
        runSave(FakeTrim())

        val claims = db.claimDao().all()
        assertEquals(3, claims.size)
        assertTrue(claims.all { it.lineId == "line-1" }, "every claim says which line it is a trick of")
        assertTrue(claims.all { it.sessionId == line.sessionId }, "all filed under the line's session")
        assertEquals(setOf("ollie", "kickflip", "shove-it"), claims.map { it.trickId }.toSet())
        assertEquals("stairs", claims.single { it.trickId == "kickflip" }.contextId)
        assertEquals("rail", claims.single { it.trickId == "shove-it" }.contextId)
        assertEquals("BAIL", claims.single { it.trickId == "shove-it" }.outcome)
        assertTrue(claims.all { it.visibility == "PRIVATE" }, "a line publishes nothing")
    }

    @Test
    fun `each segment points at its claim and its clip`() = runTest {
        seedLine()
        runSave(FakeTrim())

        val claims = db.claimDao().all().associateBy { it.trickId }
        val segments = db.lineSegmentDao().forLine("line-1")
        assertEquals(listOf("ollie", "kickflip", "shove-it"), segments.map { it.trickId }, "time order")
        segments.forEach { row ->
            val claim = assertNotNull(claims[row.trickId])
            assertEquals(claim.id, row.claimId)
            assertEquals(claim.clipId, row.clipId)
            assertNull(row.lastError)
        }
        assertEquals(3, db.clipDao().all().size, "one clip per trick")
    }

    @Test
    fun `the rotate control's turn reaches every trick's cut`() = runTest {
        seedLine()
        val trim = FakeTrim()

        runSave(trim, rotation = 90)

        assertTrue(trim.cuts.all { it.rotationDegrees == 90 })
    }

    // ---- a failure is per trick, and a retry owes only what is left -------

    @Test
    fun `one failed cut does not lose the others, and says why on its trick`() = runTest {
        seedLine()
        val trim = FakeTrim(failOn = 4_000)

        val result = runSave(trim)

        assertEquals(2, result.saved)
        assertEquals(listOf("seg-1"), result.failed)
        assertEquals(setOf("ollie", "shove-it"), db.claimDao().all().map { it.trickId }.toSet())
        val failed = assertNotNull(db.lineSegmentDao().byId("seg-1"))
        assertNull(failed.claimId)
        assertEquals("the encoder gave up", failed.lastError)
        assertEquals(0, db.clipDao().all().count { it.trimStartMs == 4_000L }, "no half-written clip row")
    }

    @Test
    fun `a retry cuts only what is outstanding and makes no second claim`() = runTest {
        seedLine()
        runSave(FakeTrim(failOn = 4_000))
        val retry = FakeTrim()

        val result = runSave(retry)

        assertEquals(LineSaveResult(saved = 1, failed = emptyList()), result)
        assertEquals(listOf(4_000L to 6_000L), retry.cuts.map { it.startMs to it.endMs })
        assertEquals(3, db.claimDao().all().size, "three tricks, three claims")
        assertNull(db.lineSegmentDao().byId("seg-1")?.lastError, "the old error is cleared")
    }

    @Test
    fun `a clip already cut for a trick is reused rather than cut twice`() = runTest {
        seedLine()
        runSave(FakeTrim(failOn = 4_000))
        // A save that died between the cut and the claim: ollie keeps its clip and has no claim.
        val ollie = db.claimDao().all().first { it.trickId == "ollie" }
        db.claimDao().delete(ollie.id)
        db.lineSegmentDao().clearClaim(ollie.id)
        val retry = FakeTrim()

        runSave(retry)

        assertEquals(
            listOf(4_000L to 6_000L),
            retry.cuts.map { it.startMs to it.endMs },
            "only the trick that was never cut is cut; ollie's clip is reused",
        )
        assertEquals(3, db.claimDao().all().size)
        assertEquals(3, db.clipDao().all().size, "no second clip for ollie")
        assertEquals(ollie.clipId, db.claimDao().all().first { it.trickId == "ollie" }.clipId)
    }

    // ---- deleting a line --------------------------------------------------

    @Test
    fun `delete keeps the claims by default, and they stop saying they are part of a line`() = runTest {
        val line = seedLine()
        runSave(FakeTrim())

        LinesRepository(db).delete("line-1")

        assertNull(db.lineDao().byId("line-1"))
        assertTrue(db.lineSegmentDao().forLine("line-1").isEmpty(), "the tricks go with the line")
        val claims = db.claimDao().all()
        assertEquals(3, claims.size, "the rider's claims stay in the Bag")
        assertTrue(claims.all { it.lineId == null })
        assertNotNull(db.sessionDao().byId(line.sessionId))
    }

    @Test
    fun `delete with its clips takes every claim, the clips and the empty session`() = runTest {
        val line = seedLine()
        runSave(FakeTrim())
        val scrapbook = ScrapbookRepository(db)

        val result = LinesRepository(db).deleteWithClaims("line-1") { scrapbook.deleteClaim(it) }

        assertEquals(LineDeleteResult(deletedClaims = 3, keptClaims = emptyList()), result)
        assertNull(db.lineDao().byId("line-1"))
        assertTrue(db.claimDao().all().isEmpty())
        assertTrue(db.clipDao().all().isEmpty())
        assertNull(db.sessionDao().byId(line.sessionId), "nothing is left under that afternoon")
    }

    @Test
    fun `a claim that cannot be deleted is kept and reported, and the line is gone anyway`() = runTest {
        seedLine()
        runSave(FakeTrim())
        val scrapbook = ScrapbookRepository(db)
        val stubborn = db.claimDao().all().first { it.trickId == "kickflip" }.id

        val result = LinesRepository(db).deleteWithClaims("line-1") { id ->
            if (id == stubborn) error("not logged in") else scrapbook.deleteClaim(id)
        }

        assertEquals(LineDeleteResult(deletedClaims = 2, keptClaims = listOf(stubborn)), result)
        assertNull(db.lineDao().byId("line-1"))
        assertEquals(listOf(stubborn), db.claimDao().all().map { it.id })
        assertNull(db.claimDao().all().single().lineId)
    }

    @Test
    fun `delete with its clips kicks the outbox once, after every withdrawal is queued, refusals included`() = runTest {
        seedLine()
        runSave(FakeTrim())
        val scrapbook = ScrapbookRepository(db)
        val stubborn = db.claimDao().all().first { it.trickId == "kickflip" }.id
        val events = mutableListOf<String>()

        val result = LinesRepository(db).deleteWithClaims("line-1", afterDeletes = { events += "kick" }) { id ->
            events += "delete"
            if (id == stubborn) error("not logged in") else scrapbook.deleteClaim(id)
        }

        assertEquals(listOf("delete", "delete", "delete", "kick"), events, "withdrawals wait for the 60 s poll otherwise")
        assertEquals(listOf(stubborn), result.keptClaims, "the screen is told which ones are still here")
    }

    @Test
    fun `delete with its clips has nothing to kick when no trick was ever saved`() = runTest {
        seedLine()
        var kicks = 0

        val result = LinesRepository(db).deleteWithClaims("line-1", afterDeletes = { kicks++ }) { error("no claims") }

        assertEquals(LineDeleteResult(deletedClaims = 0, keptClaims = emptyList()), result)
        assertEquals(0, kicks)
    }

    @Test
    fun `deleting a line also removes a cut whose claim never got written, files and all`() = runTest {
        seedLine()
        runSave(FakeTrim())
        val lines = LinesRepository(db, deleteClipFiles = { media.deleteFilesFor(it) })
        // The save died between the cut and the claim: the segment names a clip
        // and no claim, and the clip has nobody left to delete it.
        val orphanSegment = requireNotNull(lines.segment("seg-0"))
        val orphanClip = requireNotNull(db.clipDao().byId(requireNotNull(orphanSegment.clipId)))
        db.claimDao().delete(requireNotNull(orphanSegment.claimId))
        lines.updateSegment("line-1", orphanSegment.copy(claimId = null))
        assertTrue(File(orphanClip.filePath).exists(), "the cut is on disk before the delete")

        lines.delete("line-1")

        assertNull(db.clipDao().byId(orphanClip.id), "no claim, no line: the clip row has no owner")
        assertTrue(!File(orphanClip.filePath).exists(), "the cut's file goes with it")
        assertTrue(!File(orphanClip.thumbnailPath).exists())
        assertEquals(2, db.clipDao().all().size, "the two clips that still have claims are the Bag's")
    }

    @Test
    fun `delete with its clips takes the claims' files too, the way deleting one clip does`() = runTest {
        seedLine()
        runSave(FakeTrim())
        val files = db.clipDao().all().map { it.filePath }
        assertTrue(files.all { File(it).exists() })
        val scrapbook = ScrapbookRepository(db, deleteClipFiles = { media.deleteFilesFor(it) })

        LinesRepository(db, deleteClipFiles = { media.deleteFilesFor(it) })
            .deleteWithClaims("line-1") { scrapbook.deleteClaim(it) }

        assertTrue(files.none { File(it).exists() }, "no clip file is left behind")
    }

    @Test
    fun `delete takes a session that only the line was keeping`() = runTest {
        val line = seedLine()

        LinesRepository(db).delete("line-1")

        assertNull(db.sessionDao().byId(line.sessionId), "no claims, no trains, no lines: nothing is left under that afternoon")
    }

    @Test
    fun `a line deleted while a save is running ends the save quietly and leaves nothing behind`() = runTest {
        seedLine()
        val trim = FakeTrim(onCut = { LinesRepository(db).delete("line-1") })

        val result = runSave(trim)

        assertEquals(0, result.saved)
        assertNull(LinesRepository(db).line("line-1"))
        assertTrue(db.lineSegmentDao().forLine("line-1").isEmpty(), "the dead segment is not written back")
    }

    /**
     * The window the test above cannot reach: the delete commits after the
     * saver has read its clip and before `saveNewClip`'s transaction. The orphan
     * sweep has already removed the clip, and the write used to put the clip
     * row and a claim back with no files behind them (review P3-2).
     */
    @Test
    fun `a trick saved for a line that was just deleted writes nothing`() = runTest {
        seedLine()
        runSave(FakeTrim())
        val template = requireNotNull(db.clipDao().all().first()).toDomain()
        LinesRepository(db).delete("line-1")
        val before = db.claimDao().all().size

        val outcome = runCatching {
            ScrapbookRepository(db).saveNewClip(
                NewClipRequest(
                    source = source,
                    clip = template.copy(id = "late-clip"),
                    sport = Sport.SKATE,
                    trickId = "ollie",
                    contextId = "flat",
                    modifierIds = emptyList(),
                    label = "Ollie",
                    outcome = Outcome.LANDED,
                    performedAt = 1_700_000_000_000,
                    lineId = "line-1",
                    lineSegmentId = "seg-0",
                ),
            )
        }

        assertTrue(outcome.isFailure, "the line is gone, so there is nothing to attach this trick to")
        assertNull(db.clipDao().byId("late-clip"), "the clip row is not resurrected")
        assertEquals(before, db.claimDao().all().size, "and no claim is written for it")
    }

    @Test
    fun `deleting one trick's claim leaves the line and makes that trick outstanding again`() = runTest {
        val line = seedLine()
        runSave(FakeTrim())
        val claimId = db.claimDao().all().first { it.trickId == "ollie" }.id

        ScrapbookRepository(db).deleteClaim(claimId)

        assertNotNull(db.lineDao().byId("line-1"))
        assertNull(db.lineSegmentDao().byId("seg-0")?.claimId)
        assertEquals(listOf("seg-0"), LinesRepositoryOutstanding.of(line.id, db))
    }
}

/** What a retry would be owed, read the way [LineSaver] reads it. */
private object LinesRepositoryOutstanding {
    suspend fun of(lineId: String, db: dev.forgesworn.skative.data.db.SkativeDatabase): List<String> =
        dev.forgesworn.skative.core.Lines.outstanding(
            LinesRepository(db).line(lineId)?.segments.orEmpty(),
        ).map { it.id }
}
