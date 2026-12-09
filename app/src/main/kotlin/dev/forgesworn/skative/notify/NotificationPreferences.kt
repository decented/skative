package dev.forgesworn.skative.notify

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.forgesworn.skative.data.riderPreferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/** One file for the section's three settings and the ledger, so there is one DataStore on it per process. */
internal val Context.notificationsDataStore by riderPreferencesDataStore(name = "skative_notifications")

/**
 * Settings > Notifications (§25d): off by default, how often, and Wi-Fi only.
 *
 * Not part of a backup: whether this phone tells its rider things is a fact
 * about this phone, and a restore must not switch it on somewhere that never
 * asked for the permission.
 */
class NotificationPreferences(context: Context) {

    private val store = context.notificationsDataStore

    private object Keys {
        val ENABLED = booleanPreferencesKey("enabled")
        val INTERVAL_HOURS = intPreferencesKey("interval_hours")
        val WIFI_ONLY = booleanPreferencesKey("wifi_only")
    }

    val enabled: Flow<Boolean> = store.data.map { it[Keys.ENABLED] ?: false }
    val intervalHours: Flow<Int> = store.data.map { it[Keys.INTERVAL_HOURS].let(::validInterval) }
    val wifiOnly: Flow<Boolean> = store.data.map { it[Keys.WIFI_ONLY] ?: false }

    suspend fun setEnabled(value: Boolean) {
        store.edit { it[Keys.ENABLED] = value }
    }

    suspend fun setIntervalHours(hours: Int) {
        store.edit { it[Keys.INTERVAL_HOURS] = validInterval(hours) }
    }

    suspend fun setWifiOnly(value: Boolean) {
        store.edit { it[Keys.WIFI_ONLY] = value }
    }

    companion object {
        const val DEFAULT_INTERVAL_HOURS = 3

        /** "Every hour", "Every 3 hours", "Every 6 hours". */
        val INTERVAL_CHOICES = listOf(1, 3, 6)

        /** Anything but a choice on offer reads as the default. */
        fun validInterval(hours: Int?): Int = hours?.takeIf { it in INTERVAL_CHOICES } ?: DEFAULT_INTERVAL_HOURS
    }
}

/**
 * [InboxLedger] in the same DataStore as [NotificationPreferences].
 *
 * One ordered JSON list of keys per rider, oldest first (a string set would
 * lose the order "the newest 500" needs), and the held-wrap count beside it.
 * A rider with no list has not been seeded.
 */
class DataStoreInboxLedger(context: Context) : InboxLedger {

    private val store = context.notificationsDataStore
    private val json = Json
    private val listSerializer = ListSerializer(String.serializer())

    private fun keysKey(owner: String) = stringPreferencesKey("ledger_" + owner.lowercase())
    private fun heldKey(owner: String) = intPreferencesKey("held_" + owner.lowercase())

    override suspend fun load(owner: String): LedgerState? {
        val prefs = store.data.first()
        val raw = prefs[keysKey(owner)] ?: return null
        val keys = runCatching { json.decodeFromString(listSerializer, raw) }.getOrNull() ?: return null
        return LedgerState(keys, prefs[heldKey(owner)] ?: 0)
    }

    override suspend fun save(owner: String, state: LedgerState) {
        store.edit {
            it[keysKey(owner)] = json.encodeToString(listSerializer, state.keys)
            it[heldKey(owner)] = state.heldCount
        }
    }

    override suspend fun clearAll() {
        store.edit { prefs ->
            prefs.asMap().keys.map { it.name }.forEach { name ->
                when {
                    name.startsWith("ledger_") -> prefs.remove(stringPreferencesKey(name))
                    name.startsWith("held_") -> prefs.remove(intPreferencesKey(name))
                }
            }
        }
    }
}
