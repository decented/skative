package dev.forgesworn.skative.social

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.forgesworn.skative.data.riderPreferencesDataStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Which gift wraps this rider's phone has already opened (or deliberately let
 * go after opening).
 *
 * Relays hand back the newest 200 wraps on every start and refresh, with no
 * `since` that is safe (wraps are backdated up to two days). Without a memory
 * every one of them was held again whenever My Signet was quiet, and
 * decrypted again whenever it was not.
 */
interface OpenedWraps {
    suspend fun has(owner: String, wrapId: String): Boolean
    suspend fun add(owner: String, wrapId: String)
}

private val Context.openedWrapsDataStore by riderPreferencesDataStore(name = "skative_opened_wraps")

/**
 * [OpenedWraps] in a DataStore of its own: the newest [MAX_IDS] ids per rider,
 * oldest first in storage, held in memory after the first read.
 *
 * Not in Room, and not in a backup: a restore or a reinstall just forgets, and
 * the cost is one more round of decrypting what the relays still hold.
 */
class DataStoreOpenedWraps internal constructor(private val store: DataStore<Preferences>) : OpenedWraps {

    constructor(context: Context) : this(context.openedWrapsDataStore)

    private val lock = Mutex()
    private val cache = mutableMapOf<String, LinkedHashSet<String>>()

    private fun key(owner: String) = stringPreferencesKey("opened_" + owner.lowercase())

    private suspend fun idsFor(owner: String): LinkedHashSet<String> =
        cache.getOrPut(owner.lowercase()) {
            LinkedHashSet(store.data.first()[key(owner)].orEmpty().split('\n').filter { it.isNotEmpty() })
        }

    override suspend fun has(owner: String, wrapId: String): Boolean =
        lock.withLock { wrapId in idsFor(owner) }

    override suspend fun add(owner: String, wrapId: String) {
        lock.withLock {
            val current = idsFor(owner)
            if (wrapId in current) return
            // Written first, remembered after: a write that throws (a full disk,
            // or the caller cancelled) must not leave this process believing
            // the id was kept when nothing durable says so.
            val next = LinkedHashSet(current).apply {
                add(wrapId)
                while (size > MAX_IDS) remove(first())
            }
            store.edit { it[key(owner)] = next.joinToString("\n") }
            cache[owner.lowercase()] = next
        }
    }

    companion object {
        const val MAX_IDS = 2000
    }
}
