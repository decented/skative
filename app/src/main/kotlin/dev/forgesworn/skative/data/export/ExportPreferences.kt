package dev.forgesworn.skative.data.export

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.forgesworn.skative.data.riderPreferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.exportDataStore by riderPreferencesDataStore(name = "skative_export_prefs")

/**
 * When the scrapbook was last exported, and where, so the Bag can remind the
 * rider to back up before an uninstall loses it (decisions-v0.2 §7, §35) and
 * Settings can show them where the last one went.
 */
class ExportPreferences(private val context: Context) {

    private object Keys {
        val LAST_EXPORT_AT = longPreferencesKey("last_export_at")
        val LAST_EXPORT_NAME = stringPreferencesKey("last_export_name")
        val LAST_EXPORT_FOLDER = stringPreferencesKey("last_export_folder")
        val REMINDER_DISMISSED_AT = longPreferencesKey("reminder_dismissed_at")
    }

    val lastExportAt: Flow<Long?> = context.exportDataStore.data.map { prefs -> prefs[Keys.LAST_EXPORT_AT] }
    val lastExportName: Flow<String?> = context.exportDataStore.data.map { prefs -> prefs[Keys.LAST_EXPORT_NAME] }
    val lastExportFolder: Flow<String?> = context.exportDataStore.data.map { prefs -> prefs[Keys.LAST_EXPORT_FOLDER] }

    /**
     * When the rider last put away the export reminder banner. Cleared by a
     * fresh export -- the reminder's whole job is done once one actually
     * happens -- and read by [ScrapbookBackupViewModel.showReminder] to work
     * out when the banner is allowed back.
     */
    val reminderDismissedAt: Flow<Long?> = context.exportDataStore.data.map { prefs -> prefs[Keys.REMINDER_DISMISSED_AT] }

    suspend fun recordExport(
        at: Long = System.currentTimeMillis(),
        fileName: String? = null,
        folder: String? = null,
    ) {
        context.exportDataStore.edit { prefs ->
            prefs[Keys.LAST_EXPORT_AT] = at
            if (fileName != null) prefs[Keys.LAST_EXPORT_NAME] = fileName
            if (folder != null) prefs[Keys.LAST_EXPORT_FOLDER] = folder
            prefs.remove(Keys.REMINDER_DISMISSED_AT)
        }
    }

    suspend fun dismissReminder(at: Long = System.currentTimeMillis()) {
        context.exportDataStore.edit { prefs -> prefs[Keys.REMINDER_DISMISSED_AT] = at }
    }
}
