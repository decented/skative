package dev.forgesworn.skative.data

import android.content.res.AssetManager
import dev.forgesworn.skative.core.Town
import dev.forgesworn.skative.core.Towns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The towns and cities "Choose a town" searches (§46), read once from
 * `catalogue/places/gb-towns.json` in the APK's assets.
 *
 * Nothing here touches the network. A missing or unreadable file is an empty
 * list rather than a crash: the rider can still use their location.
 */
class TownCatalogue(private val assets: AssetManager) {

    private val lock = Mutex()
    private var cached: List<Town>? = null

    suspend fun all(): List<Town> = lock.withLock {
        cached ?: withContext(Dispatchers.IO) {
            runCatching {
                assets.open(ASSET).bufferedReader().use { Towns.parse(it.readText()) }
            }.getOrDefault(emptyList())
        }.also { cached = it }
    }

    suspend fun search(query: String): List<Town> = Towns.search(all(), query)

    /** Every town or city of exactly this name; there are several Newports. */
    suspend fun named(name: String): List<Town> = all().filter { it.name == name }

    private companion object {
        const val ASSET = "catalogue/places/gb-towns.json"
    }
}
