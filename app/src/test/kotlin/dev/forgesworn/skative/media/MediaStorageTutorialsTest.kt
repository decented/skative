package dev.forgesworn.skative.media

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The rider's tutorial videos are not clips (§29a): no sweep that deletes the
 * clips nothing names may touch `tutorials/`, however old they are. The
 * directory has its own sweep, keyed on tutorial rows.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MediaStorageTutorialsTest {

    private val storage = MediaStorage(ApplicationProvider.getApplicationContext<Application>())

    private fun oldFile(file: java.io.File) = file.also {
        it.parentFile?.mkdirs()
        it.writeText("x")
        it.setLastModified(System.currentTimeMillis() - MediaSweep.GRACE_MILLIS * 10)
    }

    @Test
    fun `tutorials live in the app's own files, apart from every directory a sweep reads`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        assertEquals(java.io.File(context.filesDir, "tutorials"), storage.tutorialsDir)
        val swept = listOf(storage.clipsDir, storage.thumbsDir, storage.stickersDir, storage.rollThumbsDir, storage.takesDir, storage.stagingDir)
        assertTrue(swept.none { it.canonicalFile == storage.tutorialsDir.canonicalFile || it.canonicalFile.startsWith(storage.tutorialsDir.canonicalFile) })
    }

    @Test
    fun `the tutorial sweep takes only an old file no tutorial row names`() {
        storage.tutorialsDir.listFiles()?.forEach { it.delete() }
        val orphan = oldFile(storage.tutorialFile("killed-mid-transcode"))
        val byId = oldFile(storage.tutorialFile("kept"))
        val byPath = oldFile(java.io.File(storage.tutorialsDir, "restored-name.mp4"))
        val young = storage.tutorialFile("still-writing").also { it.parentFile?.mkdirs(); it.writeText("x") }
        val strayClip = oldFile(storage.clipFile("stray-beside-tutorials"))

        val removed = storage.sweepTutorials(listOf("kept" to null, "other-id" to byPath.absolutePath))

        assertEquals(1, removed)
        assertFalse(orphan.exists(), "a transcode the OS killed leaves nothing behind for good")
        assertTrue(byId.exists() && byPath.exists(), "a file a row names is never touched")
        assertTrue(young.exists(), "a transcode may still be writing it")
        assertTrue(strayClip.exists(), "and it sweeps tutorials/ alone")
    }

    @Test
    fun `no clip sweep touches a tutorial file, old or new`() {
        val old = oldFile(storage.tutorialFile("tutorial-1"))
        val note = oldFile(java.io.File(storage.tutorialsDir, "tutorial-1.quickkeep"))
        val strayClip = oldFile(storage.clipFile("stray"))

        // The three the launch runs: orphans, takes, and an abandoned restore.
        val removed = storage.sweepOrphans(knownClipIds = emptySet(), knownSourceIds = emptySet())
        storage.sweepTakes(clipCounts = emptyMap(), trainSources = emptySet())
        storage.sweepAbandonedRestores()

        assertTrue(old.exists(), "a tutorial no clip names is still a tutorial")
        assertTrue(note.exists())
        assertTrue(removed >= 1 && !strayClip.exists(), "the sweep does sweep: a stray clip goes")
    }
}
