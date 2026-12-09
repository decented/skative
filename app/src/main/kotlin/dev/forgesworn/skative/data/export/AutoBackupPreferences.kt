package dev.forgesworn.skative.data.export

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.forgesworn.skative.data.riderPreferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.autoBackupDataStore by riderPreferencesDataStore(name = "skative_auto_backup_prefs")

/**
 * The automatic backup's own settings and its last result (decisions-v0.2
 * §35 session 4): the folder the rider picked once, on/off, the interval,
 * and enough of its history for the "last backed up" / "failing" line and
 * [AutoBackupHealth] to work from.
 *
 * A DataStore of its own rather than more keys on [ExportPreferences]: that
 * one is the manual export's own memory and has nothing to do with whether a
 * schedule exists, and the two have to be free to succeed or fail
 * independently of each other.
 */
class AutoBackupPreferences(private val context: Context) {

    private object Keys {
        val ENABLED = booleanPreferencesKey("enabled")
        val ENABLED_AT = longPreferencesKey("enabled_at")
        val INTERVAL_DAYS = intPreferencesKey("interval_days")
        val FOLDER_URI = stringPreferencesKey("folder_uri")
        val FOLDER_NAME = stringPreferencesKey("folder_name")
        val LAST_BACKUP_AT = longPreferencesKey("last_backup_at")
        val LAST_BACKUP_FILE_NAME = stringPreferencesKey("last_backup_file_name")
        val LAST_BACKUP_INCLUDED_IDENTITY = booleanPreferencesKey("last_backup_included_identity")
        val LAST_FINGERPRINT = stringPreferencesKey("last_fingerprint")
        val LAST_RUN_AT = longPreferencesKey("last_run_at")
        val LAST_FAILURE_AT = longPreferencesKey("last_failure_at")
        val LAST_FAILURE_REASON = stringPreferencesKey("last_failure_reason")
    }

    val enabled: Flow<Boolean> = context.autoBackupDataStore.data.map { it[Keys.ENABLED] ?: false }

    /**
     * When the switch was last turned on. [AutoBackupHealth] measures "no run
     * within two intervals" from `max(lastRunAt, enabledAt)`, so a schedule
     * that is switched on and then never actually runs -- a persistent
     * constraint the phone never satisfies, a WorkManager that silently drops
     * the job -- is eventually reported as failing rather than reading as
     * merely "hasn't had the chance yet" forever (review round 1, P2-7).
     */
    val enabledAt: Flow<Long?> = context.autoBackupDataStore.data.map { it[Keys.ENABLED_AT] }
    val intervalDays: Flow<Int> =
        context.autoBackupDataStore.data.map { it[Keys.INTERVAL_DAYS] ?: DEFAULT_INTERVAL_DAYS }
    val folderUri: Flow<String?> = context.autoBackupDataStore.data.map { it[Keys.FOLDER_URI] }
    val folderName: Flow<String?> = context.autoBackupDataStore.data.map { it[Keys.FOLDER_NAME] }

    /** When a zip was actually last written -- not touched by a run that only skipped. */
    val lastBackupAt: Flow<Long?> = context.autoBackupDataStore.data.map { it[Keys.LAST_BACKUP_AT] }
    val lastBackupFileName: Flow<String?> = context.autoBackupDataStore.data.map { it[Keys.LAST_BACKUP_FILE_NAME] }

    /**
     * Whether the zip [lastBackupFileName] names carries a secret key, as a
     * 0.3.x zip could with its "include my identity" setting on.
     *
     * What [AutoBackupRunner] reads to prune every other automatic zip in the
     * folder rather than only the usual newest-two, so a key-bearing zip does
     * not sit there indefinitely now that no build writes one (review round 1,
     * P1-2; §45). Recorded false by every run of this build.
     */
    val lastBackupIncludedIdentity: Flow<Boolean> =
        context.autoBackupDataStore.data.map { it[Keys.LAST_BACKUP_INCLUDED_IDENTITY] ?: false }

    /** The fingerprint at the last real write, for the skip-if-unchanged check. */
    val lastFingerprint: Flow<String?> = context.autoBackupDataStore.data.map { it[Keys.LAST_FINGERPRINT] }

    /** When the schedule last completed without throwing, write or skip -- [AutoBackupHealth]'s clock. */
    val lastRunAt: Flow<Long?> = context.autoBackupDataStore.data.map { it[Keys.LAST_RUN_AT] }
    val lastFailureAt: Flow<Long?> = context.autoBackupDataStore.data.map { it[Keys.LAST_FAILURE_AT] }
    val lastFailureReason: Flow<String?> = context.autoBackupDataStore.data.map { it[Keys.LAST_FAILURE_REASON] }

    suspend fun setEnabled(value: Boolean) {
        context.autoBackupDataStore.edit { prefs ->
            prefs[Keys.ENABLED] = value
            if (value) {
                prefs[Keys.ENABLED_AT] = System.currentTimeMillis()
            } else {
                prefs.remove(Keys.ENABLED_AT)
            }
        }
    }

    suspend fun setIntervalDays(days: Int) {
        context.autoBackupDataStore.edit { it[Keys.INTERVAL_DAYS] = days }
    }

    /**
     * @return the folder uri this replaces, if there was one -- so the caller
     *   (which holds the [android.content.ContentResolver]) can release the
     *   persisted permission on it; this class only ever stores strings
     *   (review round 1, P3).
     */
    suspend fun setFolder(uri: String, name: String): String? {
        var previous: String? = null
        context.autoBackupDataStore.edit { prefs ->
            previous = prefs[Keys.FOLDER_URI]
            prefs[Keys.FOLDER_URI] = uri
            prefs[Keys.FOLDER_NAME] = name
        }
        return previous.takeIf { it != uri }
    }

    /** A zip was written. Clears any prior failure -- the schedule is plainly working again. */
    suspend fun recordSuccess(at: Long, fileName: String, folderName: String, fingerprint: String, includedIdentity: Boolean) {
        context.autoBackupDataStore.edit { prefs ->
            prefs[Keys.LAST_BACKUP_AT] = at
            prefs[Keys.LAST_BACKUP_FILE_NAME] = fileName
            prefs[Keys.FOLDER_NAME] = folderName
            prefs[Keys.LAST_BACKUP_INCLUDED_IDENTITY] = includedIdentity
            prefs[Keys.LAST_FINGERPRINT] = fingerprint
            prefs[Keys.LAST_RUN_AT] = at
            prefs.remove(Keys.LAST_FAILURE_AT)
            prefs.remove(Keys.LAST_FAILURE_REASON)
        }
    }

    /** Nothing had changed since the last real backup. Not a failure -- the check itself succeeded. */
    suspend fun recordSkipped(at: Long) {
        context.autoBackupDataStore.edit { prefs ->
            prefs[Keys.LAST_RUN_AT] = at
            prefs.remove(Keys.LAST_FAILURE_AT)
            prefs.remove(Keys.LAST_FAILURE_REASON)
        }
    }

    /** [lastRunAt] is deliberately untouched: a failed attempt is not a completed run. */
    suspend fun recordFailure(at: Long, reason: String) {
        context.autoBackupDataStore.edit { prefs ->
            prefs[Keys.LAST_FAILURE_AT] = at
            prefs[Keys.LAST_FAILURE_REASON] = reason
        }
    }

    companion object {
        const val DEFAULT_INTERVAL_DAYS = 7
        const val DAILY_INTERVAL_DAYS = 1
    }
}
