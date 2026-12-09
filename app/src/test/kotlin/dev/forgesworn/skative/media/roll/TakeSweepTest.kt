package dev.forgesworn.skative.media.roll

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What the sweep may do with a take (decisions-v0.2 §25m).
 *
 * Deleting the wrong file here is deleting the only copy of a rider's
 * footage: since §25m the take is not in their gallery any more.
 */
class TakeSweepTest {

    private val root: File = Files.createTempDirectory("skative-takes").toFile()

    private val now = 1_800_000_000_000L

    private val old = TakeSweep.KEEP_MILLIS * 2

    @AfterTest
    fun tidy() {
        root.deleteRecursively()
    }

    private fun take(sourceId: String, ageMillis: Long): File =
        root.resolve("$sourceId.mp4").apply {
            writeText("x")
            setLastModified(now - ageMillis)
        }

    // --- the rule ----------------------------------------------------------

    @Test
    fun `a take nothing was ever cut from goes once it is old enough`() {
        assertTrue(TakeSweep.isSweepable(clipCount = 0, inTrain = false, ageMillis = old))
    }

    @Test
    fun `the one clip cut from a take is the ordinary save, and the take has done its job`() {
        assertTrue(TakeSweep.isSweepable(clipCount = 1, inTrain = false, ageMillis = old))
    }

    @Test
    fun `a second clip out of the same take keeps it`() {
        assertFalse(TakeSweep.isSweepable(clipCount = 2, inTrain = false, ageMillis = old))
    }

    @Test
    fun `a train built from the take keeps it, however many clips there are`() {
        assertFalse(TakeSweep.isSweepable(clipCount = 0, inTrain = true, ageMillis = old))
        assertFalse(TakeSweep.isSweepable(clipCount = 1, inTrain = true, ageMillis = old))
    }

    @Test
    fun `a take from this afternoon stays, whatever else is true of it`() {
        assertFalse(TakeSweep.isSweepable(clipCount = 0, inTrain = false, ageMillis = TakeSweep.KEEP_MILLIS / 2))
        assertFalse(TakeSweep.isSweepable(clipCount = 1, inTrain = false, ageMillis = TakeSweep.KEEP_MILLIS - 1))
    }

    // --- the directory -----------------------------------------------------

    @Test
    fun `the sweep takes the finished ones and leaves the rest`() {
        val abandoned = take("source-abandoned", old)
        val saved = take("source-saved", old)
        val recut = take("source-recut", old)
        val trained = take("source-train", old)
        val fresh = take("source-fresh", TakeSweep.KEEP_MILLIS / 2)

        val swept = TakeSweep.sweep(
            takesDir = root,
            clipCounts = mapOf("source-saved" to 1, "source-recut" to 2, "source-fresh" to 1),
            trainSources = setOf("source-train"),
            nowMillis = now,
        )

        // The ids come back so their rows can stop pointing at a file that
        // is not there any more.
        assertEquals(setOf("source-abandoned", "source-saved"), swept)
        assertFalse(abandoned.exists())
        assertFalse(saved.exists())
        assertTrue(recut.exists())
        assertTrue(trained.exists())
        assertTrue(fresh.exists())
    }

    @Test
    fun `a marker is not a take, and is never swept as one`() {
        val marker = TakeChoice.markerFor(root, "source-moved").apply {
            writeText("clip-1")
            setLastModified(now - old)
        }

        val swept = TakeSweep.sweep(root, emptyMap(), emptySet(), now)

        assertEquals(emptySet<String>(), swept)
        assertTrue(marker.exists())
    }

    // --- quick keeps nobody has sorted (§38c) --------------------------------

    @Test
    fun `a quick keep waiting in to sort is never old enough to go`() {
        assertFalse(
            TakeSweep.isSweepable(clipCount = 0, inTrain = false, ageMillis = old * 100, awaitingSort = true),
        )
    }

    @Test
    fun `the sweep leaves the takes waiting in to sort, and the noted ones with no row yet`() {
        val waiting = take("source-waiting", old)
        val noted = take("source-noted", old)
        QuickKeep.write(QuickKeep.markerFor(root, "source-noted"), QuickKeep.Note("roll-1", now - old))
        val sorted = take("source-sorted", old)

        val swept = TakeSweep.sweep(
            takesDir = root,
            clipCounts = mapOf("source-sorted" to 1),
            trainSources = emptySet(),
            nowMillis = now,
            toSortSources = setOf("source-waiting"),
        )

        assertEquals(setOf("source-sorted"), swept)
        assertTrue(waiting.exists())
        assertTrue(noted.exists())
        assertFalse(sorted.exists())
    }

    @Test
    fun `a quick keep that has been tagged or discarded is back on the ordinary rule`() {
        // Tagged: a clip names it, so it is not in toSortSources any more.
        // Discarded: its row is gone, so it is not either. Both are old.
        take("source-tagged", old)
        take("source-discarded", old)

        val swept = TakeSweep.sweep(
            takesDir = root,
            clipCounts = mapOf("source-tagged" to 1),
            trainSources = emptySet(),
            nowMillis = now,
            toSortSources = emptySet(),
        )

        assertEquals(setOf("source-tagged", "source-discarded"), swept)
    }

    @Test
    fun `a take tagged from to sort long after the session gets its few days from then`() {
        // Kept a week ago, tagged today: leaving To sort touched it (review
        // 2026-09-23), so the ordinary one-clip rule waits from today.
        val take = take("source-late", old)
        take.setLastModified(now)

        val swept = TakeSweep.sweep(root, mapOf("source-late" to 1), emptySet(), now)

        assertEquals(emptySet<String>(), swept)
        assertTrue(take.exists())
    }

    @Test
    fun `a quick keep note is not a take, and is never swept as one`() {
        val marker = QuickKeep.markerFor(root, "source-x").apply {
            writeText("roll-1\n1")
            setLastModified(now - old)
        }

        assertEquals(emptySet<String>(), TakeSweep.sweep(root, emptyMap(), emptySet(), now))
        assertTrue(marker.exists())
    }

    // --- putting back what a dead process left behind (§25m) ---------------

    @Test
    fun `a take whose save never wrote its row comes back`() {
        val clips = File(root, "clips").also { it.mkdirs() }
        val clip = clips.resolve("clip-1.mp4").apply { writeText("the footage") }
        val marker = TakeChoice.markerFor(root, "source-1").apply { writeText("clip-1") }

        val restored = TakeSweep.restoreAdopted(root, clips, knownClipIds = emptySet())

        assertEquals(setOf("source-1"), restored)
        assertFalse(clip.exists())
        assertFalse(marker.exists())
        assertEquals("the footage", root.resolve("source-1.mp4").readText())
    }

    @Test
    fun `a take whose clip is in the scrapbook stays a clip`() {
        val clips = File(root, "clips").also { it.mkdirs() }
        val clip = clips.resolve("clip-2.mp4").apply { writeText("the footage") }
        val marker = TakeChoice.markerFor(root, "source-2").apply { writeText("clip-2") }

        val restored = TakeSweep.restoreAdopted(root, clips, knownClipIds = setOf("clip-2"))

        assertEquals(emptySet<String>(), restored)
        assertTrue(clip.exists())
        // The note has nothing left to say.
        assertFalse(marker.exists())
        assertFalse(root.resolve("source-2.mp4").exists())
    }

    @Test
    fun `a marker whose file is nowhere is just tidied away`() {
        val clips = File(root, "clips").also { it.mkdirs() }
        val marker = TakeChoice.markerFor(root, "source-3").apply { writeText("clip-3") }

        val restored = TakeSweep.restoreAdopted(root, clips, knownClipIds = emptySet())

        assertEquals(emptySet<String>(), restored)
        assertFalse(marker.exists())
    }

    @Test
    fun `a takes directory that does not exist yet is not an error`() {
        assertEquals(emptySet(), TakeSweep.sweep(File(root, "never-rolled"), emptyMap(), emptySet(), now))
        assertEquals(emptySet(), TakeSweep.restoreAdopted(File(root, "never-rolled"), File(root, "clips"), emptySet()))
    }
}
