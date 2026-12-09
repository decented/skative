package dev.forgesworn.skative.data.export

import android.app.Application
import android.net.Uri
import android.provider.DocumentsContract
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.data.SkativeContainer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the export/restore section of Settings, and the Bag's reminder banner, show. */
sealed interface BackupState {
    data object Idle : BackupState
    data object Exporting : BackupState
    data object Restoring : BackupState
    /** [missingClips]: clips whose video was not on this phone, so the zip has no video for them. */
    data class ExportDone(val claims: Int, val clips: Int, val parts: Int = 0, val missingClips: Int = 0) : BackupState
    data class RestoreDone(val summary: RestoreSummary) : BackupState
    /**
     * [duringRestore] so Settings can say which of the two failed. The strings
     * are different, and telling a rider their export failed while they were
     * restoring is a lie about what just happened to their scrapbook.
     */
    data class Failed(val message: String, val duringRestore: Boolean = false) : BackupState
}

/** What Settings shows for "where and when the last export went". */
data class LastExportInfo(val at: Long, val fileName: String?, val folder: String?)

/**
 * Drives both the Settings "Export & restore" section and the Bag's export
 * reminder banner (decisions-v0.2 §7): a claim more than 7 days old that was
 * created after the last export means the scrapbook has unbacked-up work.
 */
class ScrapbookBackupViewModel(application: Application) : AndroidViewModel(application) {

    private val container = SkativeContainer.get(application)
    private val preferences = ExportPreferences(container.storage)
    private val autoBackupPreferences = container.autoBackupPreferences
    private val exporter = ScrapbookExporter(container.database, container.mediaStorage)
    private val importer = ScrapbookImporter(container.database, container.mediaStorage)

    /**
     * The work itself runs on the container's [BackupCoordinator] rather than
     * here: a scrapbook zip takes minutes to write, and this view model dies
     * the moment the rider leaves Settings.
     */
    private val backups = container.backups

    val state: StateFlow<BackupState> = backups.state

    /**
     * Whose scrapbook this screen would back up or restore into, or null when
     * nobody is logged in. Logged out, the database is the "guest" one, which
     * nothing carries over at login: a restore there would land clips the
     * rider never sees again, and an export would back up nothing of theirs.
     */
    val owner: String? = container.storage.owner

    private fun requireOwner(): String =
        owner ?: error("Log in with My Signet first: backups belong to an account.")

    /**
     * "File name and folder, plus the date" (decisions-v0.2 §35): what
     * Settings shows so a rider can tell whether they are covered, without
     * opening the export flow again.
     */
    val lastExport: StateFlow<LastExportInfo?> = combine(
        preferences.lastExportAt,
        preferences.lastExportName,
        preferences.lastExportFolder,
    ) { at, fileName, folder -> at?.let { LastExportInfo(it, fileName, folder) } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** [ExportReminderRule.shouldShow]'s automatic-backup gate, read fresh each time it asks. */
    private data class AutoBackupStatus(val enabled: Boolean, val failing: Boolean)

    private val autoBackupStatus: Flow<AutoBackupStatus> = combine(
        autoBackupPreferences.enabled,
        autoBackupPreferences.intervalDays,
        autoBackupPreferences.lastFailureAt,
        autoBackupPreferences.lastRunAt,
        autoBackupPreferences.enabledAt,
    ) { enabled, intervalDays, lastFailureAt, lastRunAt, enabledAt ->
        AutoBackupStatus(
            enabled = enabled,
            failing = AutoBackupHealth.isFailing(
                enabled = enabled,
                lastFailureAt = lastFailureAt,
                lastRunAt = lastRunAt,
                enabledAt = enabledAt,
                intervalMs = intervalDays * 24L * 60 * 60 * 1000,
            ),
        )
    }

    /**
     * §35's fix for the reminder that never stayed dismissed: the dismissal
     * is persisted ([ExportPreferences.reminderDismissedAt]), and once
     * dismissed the banner stays away until the *later* of two floors --
     * 30 days since the dismissal, and a fresh claim (made after the
     * dismissal, and after the last export) that has itself gone past the
     * ordinary 7-day threshold. Until both are true, nothing brings it back;
     * a fresh export clears the dismissal outright (see [export]).
     */
    val showReminder: StateFlow<Boolean> = combine(
        container.scrapbook.observeAllClaims(),
        preferences.lastExportAt,
        preferences.reminderDismissedAt,
        autoBackupStatus,
    ) { claims, lastExportAt, dismissedAt, autoBackup ->
        ExportReminderRule.shouldShow(
            claimTimestamps = claims.map { detail -> detail.claim.claimedAt },
            lastExportAt = lastExportAt,
            dismissedAt = dismissedAt,
            autoBackupOn = autoBackup.enabled,
            autoBackupFailing = autoBackup.failing,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    fun dismissReminder() {
        viewModelScope.launch { preferences.dismissReminder() }
    }

    fun resetState() = backups.reset()

    /**
     * Writes the backup, with the pubkey the phone is logged in as and never
     * a key (§45).
     */
    fun export(destination: Uri, enabledSports: Set<Sport>) {
        backups.export(discard = { discard(destination) }) {
            val identity = BackupIdentity(requireOwner())
            val resolver = getApplication<Application>().contentResolver
            val stream = resolver.openOutputStream(destination)
                ?: error("Could not open the destination file")
            val summary = stream.use {
                exporter.export(it, enabledSports.map { sport -> sport.id }.toSet(), identity)
            }
            val (fileName, folder) = describeDestination(destination)
            preferences.recordExport(fileName = fileName, folder = folder)
            BackupState.ExportDone(summary.claims, summary.clips, summary.parts, summary.missingClipIds.size)
        }
    }

    private val archive = SharedScrapbookArchive(application).also { archive ->
        container.storage.owner?.let { archive.sweep(container.storage.cacheDir) }
    }
    val hasArchive = container.storage.owner?.let(archive::availableTo) == true

    /** False once this rider's claim has finished: only export is offered then. */
    val canClaimArchive: Boolean get() = container.storage.owner?.let(archive::claimableBy) == true

    fun exportArchive(destination: Uri) {
        backups.export(discard = { discard(destination) }) {
            val owner = requireOwner()
            val resolver = getApplication<Application>().contentResolver
            val summary = withContext(Dispatchers.IO) {
                val stream = resolver.openOutputStream(destination) ?: error("Could not open the destination file")
                stream.use { archive.export(owner, it) }
            }
            BackupState.ExportDone(summary.claims, summary.clips, summary.parts, summary.missingClipIds.size)
        }
    }

    fun claimArchive() {
        backups.restore {
            val owner = requireOwner()
            BackupState.RestoreDone(archive.claim(owner, container.storage.cacheDir, importer))
        }
    }

    /**
     * Removes the document behind an export that did not finish.
     *
     * The picker creates the file before a byte is written, so a failure
     * halfway through leaves something named like a backup that is not one.
     * Deleting it is the honest end: the rider is told it failed, and there is
     * nothing left on their phone claiming otherwise.
     */
    private suspend fun discard(destination: Uri) {
        withContext(Dispatchers.IO) {
            runCatching {
                DocumentsContract.deleteDocument(getApplication<Application>().contentResolver, destination)
            }
        }
    }

    /**
     * The file name and folder the document picker returned, for Settings'
     * "last backed up to" line. Read back from the destination [Uri] rather
     * than the string the caller launched the picker with, because the
     * picker -- not the rider's request -- decides the folder and can adjust
     * the name to dodge a collision.
     */
    private suspend fun describeDestination(destination: Uri): Pair<String?, String?> = withContext(Dispatchers.IO) {
        runCatching {
            val resolver = getApplication<Application>().contentResolver
            val name = resolver.query(
                destination,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
                ?: destination.lastPathSegment
            val docId = DocumentsContract.getDocumentId(destination)
            val path = docId.substringAfter(':', docId)
            val folder = path.substringBeforeLast('/', "").ifBlank { "/" }
            name to folder
        }.getOrElse { null to null }
    }

    fun restore(source: Uri) {
        backups.restore {
            val owner = requireOwner()
            val resolver = getApplication<Application>().contentResolver
            val stream = resolver.openInputStream(source) ?: error("Could not open the selected file")
            // Restoring is not logging in (§45): a backup naming another
            // account is refused rather than merged into this one.
            BackupState.RestoreDone(stream.use { importer.restore(it, owner = owner) })
        }
    }

    companion object {
        fun factory(application: Application): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    ScrapbookBackupViewModel(application) as T
            }
    }
}
