package dev.forgesworn.skative.data.export

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.R
import dev.forgesworn.skative.ui.settings.statusLabel
import kotlin.test.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertTrue

/** Disclose readable backups before a rider picks a document or grants access to a folder. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ExportDisclosureTest {

    private val summary: String
        get() = ApplicationProvider.getApplicationContext<Application>()
            .getString(R.string.export_scrapbook_summary)

    @Test
    fun `the export summary says the zip carries the friends door`() {
        assertTrue(summary.contains("friends", ignoreCase = true), summary)
        assertTrue(summary.contains("keys", ignoreCase = true), summary)
        assertTrue(summary.contains("in-person", ignoreCase = true), summary)
    }

    @Test fun `both backup choices explain who can read the ZIP`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        for (text in listOf(summary, app.getString(R.string.automatic_backup_summary))) {
            assertTrue(text.contains("unencrypted", ignoreCase = true), text)
            assertTrue(text.contains("anyone", ignoreCase = true), text)
            assertTrue(text.contains("private", ignoreCase = true), text)
        }
    }

    @Test fun `status distinguishes overdue and failed schedules even with a previous ZIP`() {
        val state = AutoBackupUiState(enabled = true)
        assertEquals(R.string.automatic_backup_waiting, state.statusLabel())
        val written = state.copy(lastBackupAt = 1L)
        assertEquals(R.string.automatic_backup_on_schedule, written.statusLabel())
        val overdue = written.copy(failing = true)
        assertEquals(R.string.automatic_backup_overdue, overdue.statusLabel())
        val failed = overdue.copy(failureReason = "Folder unavailable")
        assertEquals(R.string.automatic_backup_failed, failed.statusLabel())
        assertEquals(R.string.automatic_backup_off, failed.copy(enabled = false).statusLabel())
    }
}
