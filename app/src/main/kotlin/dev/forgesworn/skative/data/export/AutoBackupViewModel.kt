package dev.forgesworn.skative.data.export

import android.app.Application
import android.content.Intent
import kotlinx.coroutines.sync.withLock
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.forgesworn.skative.data.SkativeContainer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** What Settings' "Automatic backup" section shows (decisions-v0.2 §35 session 4). */
data class AutoBackupUiState(
    val enabled: Boolean = false,
    val intervalDays: Int = AutoBackupPreferences.DEFAULT_INTERVAL_DAYS,
    val folderName: String? = null,
    val lastBackupAt: Long? = null,
    val lastBackupFileName: String? = null,
    val failing: Boolean = false,
    val failureReason: String? = null,
)

/**
 * Drives the "Automatic backup" section of Settings: the on/off switch, the
 * folder picker, the interval and "Back up now"
 * (decisions-v0.2 §35 session 4).
 *
 * Reading and writing go straight to [AutoBackupPreferences] and
 * [AutoBackupScheduler] rather than through [AutoBackupRunner] directly --
 * the actual write happens in [AutoBackupWorker], on WorkManager's own
 * lifecycle, for the reason [dev.forgesworn.skative.data.export
 * .BackupCoordinator] exists for the manual export: a rider who taps "Back up
 * now" and leaves Settings must not cancel it.
 */
class AutoBackupViewModel(application: Application) : AndroidViewModel(application) {

    private val container = SkativeContainer.get(application)
    private val preferences = container.autoBackupPreferences
    private val scheduler = container.autoBackupScheduler

    /** Null logged out: the guest scrapbook is never backed up (see [ScrapbookBackupViewModel.owner]). */
    val owner: String? = container.storage.owner

    /** Settings, on their own so the [combine] below stays within the typed 4-flow overload. */
    private data class Settings(
        val enabled: Boolean,
        val intervalDays: Int,
        val folderName: String?,
    )

    /** History, likewise -- what [AutoBackupHealth] and the "last backed up" line read from. */
    private data class History(
        val lastBackupAt: Long?,
        val lastBackupFileName: String?,
        val lastFailureAt: Long?,
        val lastRunAt: Long?,
        val enabledAt: Long?,
        val lastFailureReason: String?,
    )

    /** [AutoBackupHealth]'s floor: split from the rest of [History] so the [combine] below stays within the 5-flow overload. */
    private data class HealthFloor(val lastFailureAt: Long?, val lastRunAt: Long?, val enabledAt: Long?)

    private val settings = combine(
        preferences.enabled,
        preferences.intervalDays,
        preferences.folderName,
        ::Settings,
    )

    private val healthFloor = combine(
        preferences.lastFailureAt,
        preferences.lastRunAt,
        preferences.enabledAt,
        ::HealthFloor,
    )

    private val history = combine(
        preferences.lastBackupAt,
        preferences.lastBackupFileName,
        healthFloor,
        preferences.lastFailureReason,
    ) { lastBackupAt, lastBackupFileName, floor, lastFailureReason ->
        History(
            lastBackupAt = lastBackupAt,
            lastBackupFileName = lastBackupFileName,
            lastFailureAt = floor.lastFailureAt,
            lastRunAt = floor.lastRunAt,
            enabledAt = floor.enabledAt,
            lastFailureReason = lastFailureReason,
        )
    }

    val state: StateFlow<AutoBackupUiState> = combine(settings, history) { s, h ->
        AutoBackupUiState(
            enabled = s.enabled,
            intervalDays = s.intervalDays,
            folderName = s.folderName,
            lastBackupAt = h.lastBackupAt,
            lastBackupFileName = h.lastBackupFileName,
            failing = AutoBackupHealth.isFailing(
                enabled = s.enabled,
                lastFailureAt = h.lastFailureAt,
                lastRunAt = h.lastRunAt,
                enabledAt = h.enabledAt,
                intervalMs = s.intervalDays * 24L * 60 * 60 * 1000,
            ),
            failureReason = h.lastFailureReason,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AutoBackupUiState())

    private val _folderPickError = MutableStateFlow<String?>(null)

    /** Set when picking a folder failed -- Settings shows it rather than the app crashing (review round 1, P3). */
    val folderPickError: StateFlow<String?> = _folderPickError.asStateFlow()

    fun dismissFolderPickError() {
        _folderPickError.value = null
    }

    /**
     * The rider picked a folder with `ACTION_OPEN_DOCUMENT_TREE`.
     *
     * Takes the persistable permission itself, in a try rather than letting
     * whatever `takePersistableUriPermission` throws reach the composable
     * unguarded (review round 1, P3) -- a provider that does not actually
     * support persistable permissions, or a picker result Android has
     * already forgotten about by the time this runs, must show as "try
     * again", not a crash. On success, releases the *previous* folder's
     * permission, since a rider is free to point this at as many folders as
     * they like over time and nothing else was ever going to give it back.
     */
    fun setFolder(uri: Uri) {
        viewModelScope.launch {
            val app = getApplication<Application>()
            val resolver = app.contentResolver
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            val owner = container.storage.owner ?: return@launch
            folderLock.withLock {
                val grants = app.getSharedPreferences("skative_backup_folders", android.content.Context.MODE_PRIVATE)
                val took = runCatching { resolver.takePersistableUriPermission(uri, flags) }
                if (took.isFailure) {
                    _folderPickError.value = took.exceptionOrNull()?.message ?: "Could not use that folder"
                    return@withLock
                }
                val label = SafFolderTarget.labelFor(app, uri)
                val previous = preferences.setFolder(uri.toString(), label)
                if (grants.edit().putString(owner, uri.toString()).commit() &&
                    previous != null && previous !in grants.all.values) {
                    runCatching { resolver.releasePersistableUriPermission(Uri.parse(previous), flags) }
                }
            }
        }
    }

    /** Settings only offers this once a folder is chosen. */
    fun setEnabled(value: Boolean) {
        if (value && owner == null) return
        viewModelScope.launch {
            preferences.setEnabled(value)
            if (value) {
                scheduler.schedule(preferences.intervalDays.first())
            } else {
                scheduler.cancel()
            }
        }
    }

    fun setIntervalDays(days: Int) {
        viewModelScope.launch {
            preferences.setIntervalDays(days)
            if (owner != null && preferences.enabled.first()) scheduler.schedule(days)
        }
    }

    fun backUpNow() {
        if (owner == null) return
        scheduler.runNow()
    }

    companion object {
        private val folderLock = kotlinx.coroutines.sync.Mutex()
        fun factory(application: Application): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = AutoBackupViewModel(application) as T
            }
    }
}
