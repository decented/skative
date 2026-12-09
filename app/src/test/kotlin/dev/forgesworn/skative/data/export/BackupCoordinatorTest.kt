package dev.forgesworn.skative.data.export

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * What happens to a backup the rider walks away from (decisions-v0.2 §7).
 *
 * The old export ran on the Settings view model's scope, so leaving the screen
 * cancelled it mid-write: a truncated zip sat at the name the rider had
 * chosen, and the state never became Failed. Nothing on the phone said the
 * backup was not a backup.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BackupCoordinatorTest {

    private fun scope() = TestScope(UnconfinedTestDispatcher())

    @Test
    fun `an exporter that throws halfway leaves Failed on screen and no half-written file`() = runTest {
        val partial = File.createTempFile("skative-backup", ".zip").apply { writeText("PK half a zip") }
        val coordinator = BackupCoordinator(scope())

        coordinator.export(discard = { partial.delete() }) {
            error("the card came out mid-write")
        }

        val state = coordinator.state.value
        assertIs<BackupState.Failed>(state)
        assertEquals("the card came out mid-write", state.message)
        assertFalse(state.duringRestore, "this was an export, and the copy on screen has to say so")
        assertFalse(partial.exists(), "a truncated zip was left at the destination the rider chose")
    }

    @Test
    fun `a restore that throws is reported as a restore, not as an export`() = runTest {
        val coordinator = BackupCoordinator(scope())

        coordinator.restore { error("that zip is not one of ours") }

        val state = coordinator.state.value
        assertIs<BackupState.Failed>(state)
        assertTrue(state.duringRestore)
    }

    @Test
    fun `an export that finishes is not discarded`() = runTest {
        val kept = File.createTempFile("skative-backup", ".zip").apply { writeText("a whole zip") }
        val coordinator = BackupCoordinator(scope())

        coordinator.export(discard = { kept.delete() }) { BackupState.ExportDone(claims = 4, clips = 9) }

        assertEquals(BackupState.ExportDone(4, 9), coordinator.state.value)
        assertTrue(kept.exists())
        kept.delete()
    }

    @Test
    fun `the result survives the screen that started the work going away`() = runTest {
        // The scope is the container's, so nothing about a view model dying
        // reaches it: the state is still there for the next screen to read.
        val coordinator = BackupCoordinator(scope())
        coordinator.export(discard = {}) { BackupState.ExportDone(claims = 1, clips = 1) }

        assertEquals(BackupState.ExportDone(1, 1), coordinator.state.value)
    }
}
