package dev.forgesworn.skative.update

import android.content.Context
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.updateDataStore by preferencesDataStore(name = "skative_update_prefs")

/**
 * Persists when Skative last checked the release relays, so the automatic
 * check (docs/decisions-v0.2.md §8: "at most once per 6 hours") survives
 * process death. A user-initiated "Check for updates" tap bypasses this
 * entirely — see [UpdateChecker.checkNow].
 *
 * It also holds how the last install ended, for the same reason and a harder
 * one: an install does not merely outlive the screen that started it, it
 * *kills the process that started it*. See [InstallFailure].
 */
class UpdatePreferences(private val context: Context) {

    private object Keys {
        val LAST_CHECKED_AT_MILLIS = longPreferencesKey("last_checked_at_millis")
        val LAST_INSTALL_FAILURE_REASON = stringPreferencesKey("last_install_failure_reason")
        val LAST_INSTALL_FAILURE_VERSION_CODE = intPreferencesKey("last_install_failure_version_code")
        val PENDING_INSTALL_VERSION_CODE = intPreferencesKey("pending_install_version_code")
        val PENDING_INSTALL_TARGET_VERSION_NAME = stringPreferencesKey("pending_install_target_version_name")
    }

    val lastCheckedAtMillis: Flow<Long?> = context.updateDataStore.data.map { prefs ->
        prefs[Keys.LAST_CHECKED_AT_MILLIS]
    }

    suspend fun setLastCheckedAtMillis(millis: Long) {
        context.updateDataStore.edit { prefs -> prefs[Keys.LAST_CHECKED_AT_MILLIS] = millis }
    }

    /** How the last install ended badly, or null if the last one did not. */
    val lastInstallFailure: Flow<InstallFailure?> = context.updateDataStore.data.map { prefs ->
        val reason = prefs[Keys.LAST_INSTALL_FAILURE_REASON] ?: return@map null
        InstallFailure(
            reason = reason,
            appVersionCode = prefs[Keys.LAST_INSTALL_FAILURE_VERSION_CODE] ?: 0,
        )
    }

    /** Records [failure], or clears what is recorded when it is null. */
    suspend fun setLastInstallFailure(failure: InstallFailure?) {
        context.updateDataStore.edit { prefs ->
            if (failure == null) {
                prefs.remove(Keys.LAST_INSTALL_FAILURE_REASON)
                prefs.remove(Keys.LAST_INSTALL_FAILURE_VERSION_CODE)
            } else {
                prefs[Keys.LAST_INSTALL_FAILURE_REASON] = failure.reason
                prefs[Keys.LAST_INSTALL_FAILURE_VERSION_CODE] = failure.appVersionCode
            }
        }
    }

    /**
     * An install this device started and has not yet told the rider landed --
     * see [PendingInstall]. Written just before the point of no return (the
     * PackageInstaller commit, or the ACTION_VIEW handoff) and read back by
     * [UpdateLandedNotifier], often from a process that did not exist when it
     * was written.
     */
    suspend fun takePendingInstall(): PendingInstall? {
        var taken: PendingInstall? = null
        context.updateDataStore.edit { prefs ->
            val versionCode = prefs[Keys.PENDING_INSTALL_VERSION_CODE] ?: return@edit
            taken = PendingInstall(versionCode, prefs[Keys.PENDING_INSTALL_TARGET_VERSION_NAME])
            prefs.remove(Keys.PENDING_INSTALL_VERSION_CODE)
            prefs.remove(Keys.PENDING_INSTALL_TARGET_VERSION_NAME)
        }
        return taken
    }

    /** Records [pending], or clears what is recorded when it is null. */
    suspend fun setPendingInstall(pending: PendingInstall?) {
        context.updateDataStore.edit { prefs ->
            if (pending == null) {
                prefs.remove(Keys.PENDING_INSTALL_VERSION_CODE)
                prefs.remove(Keys.PENDING_INSTALL_TARGET_VERSION_NAME)
            } else {
                prefs[Keys.PENDING_INSTALL_VERSION_CODE] = pending.appVersionCode
                if (pending.targetVersionName != null) {
                    prefs[Keys.PENDING_INSTALL_TARGET_VERSION_NAME] = pending.targetVersionName
                } else {
                    prefs.remove(Keys.PENDING_INSTALL_TARGET_VERSION_NAME)
                }
            }
        }
    }
}
