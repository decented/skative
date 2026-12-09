package dev.forgesworn.skative.data

import android.content.res.AssetManager
import dev.forgesworn.skative.core.Catalogue
import dev.forgesworn.skative.core.CatalogueLoader
import dev.forgesworn.skative.core.CatalogueSearch
import dev.forgesworn.skative.core.Context
import dev.forgesworn.skative.core.Modifier
import dev.forgesworn.skative.core.ModifierGroup
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.Trick
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import java.io.IOException

/**
 * The trick catalogue, read from the JSON bundled as assets. The asset files
 * are copied from the repository's `catalogue/` directory by a Gradle task, so
 * there is exactly one source of truth for trick ids.
 */
class CatalogueRepository(private val assets: AssetManager) {

    private val cache = mutableMapOf<Sport, Catalogue>()
    private val lock = Mutex()

    /**
     * The catalogue for [sport], read once and cached.
     *
     * A file that will not parse throws [CatalogueUnreadable] rather than a
     * `SerializationException` from three frames down. The asset is built into
     * the APK, so this is not a network failure that will come right on the
     * next try -- it is a broken build, and the rider is entitled to be told
     * which sport is broken rather than shown "Unexpected JSON token at offset
     * 41277".
     */
    suspend fun catalogue(sport: Sport): Catalogue = lock.withLock {
        cache[sport] ?: withContext(Dispatchers.IO) {
            try {
                assets.open("catalogue/${sport.id}.json").bufferedReader().use { it.readText() }
                    .let(CatalogueLoader::parse)
            } catch (failure: SerializationException) {
                throw CatalogueUnreadable(sport, failure)
            } catch (failure: IOException) {
                throw CatalogueUnreadable(sport, failure)
            }
        }.also { cache[sport] = it }
    }

    suspend fun searchTricks(sport: Sport, query: String, limit: Int = 30): List<Trick> =
        CatalogueSearch.tricks(catalogue(sport), query, limit)

    suspend fun trick(sport: Sport, trickId: String): Trick? = catalogue(sport).trick(trickId)

    suspend fun context(sport: Sport, contextId: String): Context? = catalogue(sport).context(contextId)

    suspend fun contextsFor(sport: Sport, trickId: String): List<Context> =
        CatalogueSearch.contextsFor(catalogue(sport), trickId)

    suspend fun modifiersByGroup(sport: Sport): List<Pair<ModifierGroup, List<Modifier>>> =
        CatalogueSearch.modifiersByGroup(catalogue(sport))

    suspend fun modifiers(sport: Sport, ids: List<String>): List<Modifier> {
        val catalogue = catalogue(sport)
        return ids.mapNotNull { catalogue.modifier(it) }
    }

    suspend fun relatedTo(sport: Sport, trickId: String): List<Trick> =
        CatalogueSearch.relatedTo(catalogue(sport), trickId)

    suspend fun nextAfter(sport: Sport, trickId: String): List<Pair<Trick, String>> =
        CatalogueSearch.nextAfter(catalogue(sport), trickId)
}

/**
 * The catalogue for one sport could not be read out of the APK's assets.
 *
 * Its own type so a caller can say which sport is unusable and mean it. There
 * is no recovery: the file is compiled into the build, so a bad one is a
 * release that should not have shipped, and the honest thing is to name it.
 */
class CatalogueUnreadable(val sport: Sport, cause: Throwable) : RuntimeException(
    "The ${sport.displayName} trick catalogue in this build is unreadable. " +
        "Please report it -- nothing you have filmed is affected.",
    cause,
)
