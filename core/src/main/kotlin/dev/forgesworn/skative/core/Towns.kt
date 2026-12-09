package dev.forgesworn.skative.core

import java.text.Normalizer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** One city or town from `catalogue/places/gb-towns.json` (OpenStreetMap, ODbL). */
@Serializable
data class Town(
    val name: String,
    val lat: Double,
    val lon: Double,
    val kind: String,
    val population: Int? = null,
)

@Serializable
private data class TownFile(val towns: List<Town> = emptyList())

object Towns {

    private val json = Json { ignoreUnknownKeys = true }
    private val marks = Regex("\\p{Mn}+")

    /** As many matches as the sheet shows. */
    const val SEARCH_LIMIT: Int = 20

    /** The bundled list, in file order: most populous first. */
    fun parse(text: String): List<Town> = json.decodeFromString<TownFile>(text).towns

    /**
     * The towns a typed query finds, offline.
     *
     * Case and accents do not matter ("bronte" finds "Brontë"). Names that
     * start with the query come first, then names that contain it; inside each
     * group the list's own order stands, which is by population, so "sh" offers
     * Sheffield before Shoreham.
     */
    fun search(towns: List<Town>, query: String, limit: Int = SEARCH_LIMIT): List<Town> {
        val needle = fold(query)
        if (needle.isEmpty()) return emptyList()
        val prefix = ArrayList<Town>()
        val inside = ArrayList<Town>()
        for (town in towns) {
            val name = fold(town.name)
            when {
                name.startsWith(needle) -> prefix += town
                name.contains(needle) -> inside += town
            }
            // The prefix group fills the list first, so nothing later can get in.
            if (prefix.size >= limit) break
        }
        return (prefix + inside).take(limit)
    }

    /** Lower case with the accents taken off, for comparing what a rider typed to a name. */
    internal fun fold(text: String): String =
        Normalizer.normalize(text.trim(), Normalizer.Form.NFD).replace(marks, "").lowercase()
}
