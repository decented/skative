package dev.forgesworn.skative.data

import android.media.MediaMetadataRetriever
import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.data.db.RoomTest
import dev.forgesworn.skative.media.*
import dev.forgesworn.skative.protocol.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.nio.file.Files
import kotlin.test.*

class PartsRepositoryTest : RoomTest() {
    private val directory = Files.createTempDirectory("parts-save").toFile()
    private val media get() = MediaStorage(ApplicationProvider.getApplicationContext())
    private val frames = FrameExtractor(null) { object : MediaMetadataRetriever() {
        override fun extractMetadata(keyCode: Int): String? = when (keyCode) {
            METADATA_KEY_DURATION -> "125000"
            METADATA_KEY_VIDEO_WIDTH -> "1280"
            METADATA_KEY_VIDEO_HEIGHT -> "720"
            else -> null
        }
    } }
    private val repository by lazy { PartsRepository(db, media, frames) { 1 } }
    private suspend fun request() = PartSaveRequest("a".repeat(64), "October", "skate",
        PartPlan.build(listOf(PartClip("source", "Card label", "/source.mp4", 0, 120000)), true, ClipSound.ON, null, { 1920 to 1080 }),
        mapOf("source" to PartSourceInfo("Real trick label", "ollie")))
    @AfterTest fun cleanup() = runBlocking<Unit> {
        db.partDao().all().forEach { media.partFile(it.id).delete(); media.partPosterFile(it.id).delete() }
        directory.deleteRecursively()
    }

    @Test fun `saved render survives cache deletion with actual metadata and source chapters`() = runBlocking<Unit> {
        val cache = directory.resolve("render.mp4").apply { writeText("render") }
        val req = request(); val id = repository.save(cache, req); cache.delete()
        val row = assertNotNull(db.partDao().byId(id))
        assertEquals("render", java.io.File(row.filePath).readText()); assertEquals("PRIVATE", row.visibility)
        assertEquals(125000, row.durationMs.toInt()); assertEquals(1280, row.width); assertEquals(720, row.height)
        assertEquals(Digests.sha256("render".toByteArray()).toHex(), row.renderSha256)
        val chapter = Json.decodeFromString<List<PartSourceChapter>>(row.chapters).single()
        assertEquals("source", chapter.claimId); assertEquals("Real trick label", chapter.label); assertEquals("ollie", chapter.trickId)
        assertEquals(req.plan.timings[1].startMs, chapter.startMs)
        assertTrue(db.outboxDao().runnable().isEmpty())
    }

    @Test fun `a part made from a flagged clip is flagged and one made from clean clips is free`() = runBlocking<Unit> {
        val flaggedSource = mapOf("source" to PartSourceInfo("Real trick label", "ollie", notForU18 = true))
        val flagged = repository.save(directory.resolve("a.mp4").apply { writeText("render a") }, request().copy(sources = flaggedSource))
        val clean = repository.save(directory.resolve("b.mp4").apply { writeText("render b") }, request())
        assertTrue(assertNotNull(db.partDao().byId(flagged)).notForU18)
        assertFalse(assertNotNull(db.partDao().byId(clean)).notForU18)
    }

    @Test fun `the exporter copy in shared-out is removed once the part is saved`() = runBlocking<Unit> {
        val sharedOut = directory.resolve("shared-out").apply { mkdirs() }
        val copy = sharedOut.resolve("part-1.mp4").apply { writeText("render") }
        val id = repository.save(copy, request())
        assertFalse(copy.exists(), "the full second copy of the footage must not linger in the cache")
        assertEquals("render", java.io.File(assertNotNull(db.partDao().byId(id)).filePath).readText())
    }

    @Test fun `failed save removes partial owned render without touching source`() = runBlocking<Unit> {
        val cache = directory.resolve("render.mp4").apply { writeText("render") }
        val before = media.partsDir.listFiles().orEmpty().map { it.name }.toSet()
        assertFailsWith<NoSuchElementException> { repository.save(cache, request().copy(sources = emptyMap())) }
        assertEquals(before, media.partsDir.listFiles().orEmpty().map { it.name }.toSet())
        assertTrue(cache.exists()); assertTrue(db.partDao().all().isEmpty())
    }
}
