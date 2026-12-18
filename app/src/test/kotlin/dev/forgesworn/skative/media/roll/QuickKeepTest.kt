package dev.forgesworn.skative.media.roll

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The note that stands guard over a quick keep until its row is written, and
 * what the next launch does with one (decisions-v0.2 §38c).
 */
class QuickKeepTest {

    private val root: File = Files.createTempDirectory("skative-quick").toFile()

    @AfterTest
    fun tidy() {
        root.deleteRecursively()
    }

    @Test
    fun `a note is named after the take and reads back what was written`() {
        val marker = QuickKeep.markerFor(root, "source-1")
        QuickKeep.write(marker, QuickKeep.Note("roll-a", 1_800_000_000_000L))

        assertEquals("source-1.tosort", marker.name)
        assertEquals(QuickKeep.Note("roll-a", 1_800_000_000_000L), QuickKeep.read(marker))
        assertEquals(setOf("source-1"), QuickKeep.guarded(root))
    }

    @Test
    fun `a note that is not one of ours reads as nothing`() {
        val marker = QuickKeep.markerFor(root, "source-2").apply { writeText("") }
        assertNull(QuickKeep.read(marker))
        marker.writeText("roll-a\nnot a number")
        assertNull(QuickKeep.read(marker))
        assertNull(QuickKeep.read(File(root, "missing.tosort")))
    }

    @Test
    fun `only notes are notes`() {
        root.resolve("source-3.mp4").writeText("x")
        root.resolve("source-3.moved").writeText("clip")
        QuickKeep.write(QuickKeep.markerFor(root, "source-4"), QuickKeep.Note("r", 1))

        assertEquals(listOf("source-4.tosort"), QuickKeep.markers(root).map { it.name })
        assertEquals(emptyList(), QuickKeep.markers(File(root, "never-rolled")))
    }

    @Test
    fun `a note carries its failed attempts, and an old two-line note reads as none`() {
        val marker = QuickKeep.markerFor(root, "source-5")
        QuickKeep.write(marker, QuickKeep.Note("roll-a", 7L, failedAttempts = 3))
        assertEquals(QuickKeep.Note("roll-a", 7L, 3), QuickKeep.read(marker))

        marker.writeText("roll-a\n7")
        assertEquals(QuickKeep.Note("roll-a", 7L, 0, writer = null), QuickKeep.read(marker))
    }

    // --- the launch ----------------------------------------------------------

    private val started = 1_800_000_000_000L

    /** Written by a process that has since died. */
    private val before = started - 60_000L

    @Test
    fun `a note whose row made it has done its job`() {
        assertEquals(QuickKeep.Recovery.DROP, recovery(hasRow = true, hasTake = true, at = before))
        assertEquals(QuickKeep.Recovery.DROP, recovery(hasRow = true, hasTake = false, at = started))
    }

    @Test
    fun `a note with no take is a write that never produced footage`() {
        assertEquals(QuickKeep.Recovery.DROP, recovery(hasRow = false, hasTake = false, at = before))
    }

    @Test
    fun `startup leaves the marker in place before the current writer creates the file`() {
        val marker = QuickKeep.markerFor(root, "keep")
        QuickKeep.write(marker, QuickKeep.Note("roll", started))
        val note = requireNotNull(QuickKeep.read(marker))
        // Even if the clock was moved backwards since the process started.
        assertEquals(QuickKeep.Recovery.WAIT, QuickKeep.recoveryOf(false, false, before, started, note.writer))
        assertEquals(QuickKeep.Recovery.WAIT, recovery(hasRow = false, hasTake = false, at = started))
    }

    @Test
    fun `an immediate restart recovers footage from the old writer even within filesystem clock slack`() {
        val marker = QuickKeep.markerFor(root, "keep")
        QuickKeep.write(marker, QuickKeep.Note("roll", started, writer = "previous-process"))
        val note = requireNotNull(QuickKeep.read(marker))
        assertEquals(QuickKeep.Recovery.REGISTER, QuickKeep.recoveryOf(false, true, started, started, note.writer))
        assertEquals(QuickKeep.Recovery.DROP, QuickKeep.recoveryOf(false, false, started, started, note.writer))
    }

    @Test
    fun `a note from a process that died is registered at once, however young`() {
        // Seconds before this process started is still a dead process's note:
        // nothing is writing that take any more (review 2026-09-23).
        assertEquals(QuickKeep.Recovery.REGISTER, recovery(hasRow = false, hasTake = true, at = before))
        assertEquals(
            QuickKeep.Recovery.REGISTER,
            recovery(hasRow = false, hasTake = true, at = started - QuickKeep.CLOCK_SLACK_MILLIS - 1),
        )
    }

    @Test
    fun `a note this process wrote may be a keep still writing, and is left to its own write`() {
        assertEquals(QuickKeep.Recovery.WAIT, recovery(hasRow = false, hasTake = true, at = started + 5_000))
        // A filesystem that rounds to the second can date it just before start.
        assertEquals(QuickKeep.Recovery.WAIT, recovery(hasRow = false, hasTake = true, at = started - 500))
    }

    private fun recovery(hasRow: Boolean, hasTake: Boolean, at: Long) =
        QuickKeep.recoveryOf(hasRow = hasRow, hasTake = hasTake, noteModifiedAt = at, processStartedAt = started)

    // --- a take that will not register ---------------------------------------

    @Test
    fun `a take that still decodes never loses its note, however often it fails`() {
        val note = QuickKeep.Note("roll-a", 1L, failedAttempts = 1_000)
        assertEquals(note.copy(failedAttempts = 0), QuickKeep.afterFailure(note, takeDecodes = true))
    }

    @Test
    fun `one bad launch does not drop the note of a take that will not decode`() {
        val note = QuickKeep.Note("roll-a", 1L, failedAttempts = 0)
        assertEquals(note.copy(failedAttempts = 1), QuickKeep.afterFailure(note, takeDecodes = false))
    }

    @Test
    fun `a take that has failed to decode on enough launches is let go`() {
        val nearly = QuickKeep.Note("roll-a", 1L, failedAttempts = QuickKeep.GIVE_UP_ATTEMPTS - 2)
        val last = QuickKeep.Note("roll-a", 1L, failedAttempts = QuickKeep.GIVE_UP_ATTEMPTS - 1)
        assertEquals(last, QuickKeep.afterFailure(nearly, takeDecodes = false))
        assertNull(QuickKeep.afterFailure(last, takeDecodes = false))
    }

    @Test
    fun `a playable take breaks the failed decode streak when the database is full`() {
        val marker = QuickKeep.markerFor(root, "retry")
        val note = QuickKeep.Note("roll-a", 7L, QuickKeep.GIVE_UP_ATTEMPTS - 1)
        QuickKeep.write(marker, requireNotNull(QuickKeep.afterFailure(note, takeDecodes = true)))
        val retry = requireNotNull(QuickKeep.read(marker))
        assertEquals(note.copy(failedAttempts = 1), QuickKeep.afterFailure(retry, takeDecodes = false))
    }

    // --- leaving To sort -----------------------------------------------------

    @Test
    fun `the takes that left to sort are the ones to touch`() {
        assertEquals(setOf("b"), QuickKeep.leftToSort(setOf("a", "b"), setOf("a", "c")))
        assertEquals(emptySet(), QuickKeep.leftToSort(emptySet(), setOf("a")))
    }
}
